package com.example.data

import android.util.Log
import com.example.model.GenerationMode
import com.example.model.PromptLanguage
import com.example.model.StoryboardPlan
import com.example.model.VideoDurationOption
import com.example.model.VideoStyle
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "PromptStoryboardService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class PromptStoryboardService {

    private val storyboardSchema = Schema.obj(
        properties = mapOf(
            "detectedLanguage" to Schema.string(
                description = "Detected input language: 'Urdu' or 'English'"
            ),
            "basePrompt" to Schema.string(
                description = "Rich English visual prompt (60-110 words) for the opening 8-second scene tailored to the requested video style."
            ),
            "continuationPrompts" to Schema.array(
                items = Schema.string(),
                description = "Sequential English continuation prompts (35-65 words each) describing how action, camera, and atmosphere evolve smoothly across subsequent 7-second extensions."
            ),
            "styleSummary" to Schema.string(
                description = "Short 1-sentence summary of the visual mood and camera treatment."
            )
        )
    )

    private val systemPrompt = content {
        text(
            "You are an expert AI film director and Urdu-to-English visual translator for Veo 3.1 video generation. " +
                "Given a user prompt (which may be in Urdu Nastaliq script, Roman Urdu, or English), a video style, " +
                "a generation mode (Text-to-Video or Image-to-Video), and a target extension count, produce a cohesive multi-scene storyboard. " +
                "Always translate Urdu accurately into vivid English visual imagery without losing cultural or emotional nuance. " +
                "Do not include text overlays or subtitles in the scene descriptions."
        )
    }

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = storyboardSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW),
            systemInstruction = systemPrompt
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL),
            systemInstruction = systemPrompt
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    suspend fun createStoryboard(
        rawPrompt: String,
        language: PromptLanguage,
        style: VideoStyle,
        mode: GenerationMode,
        duration: VideoDurationOption
    ): StoryboardPlan {
        val continuationCount = (duration.segmentCount - 1).coerceAtLeast(1)
        val userDirective = buildString {
            appendLine("User prompt (${language.label}): $rawPrompt")
            appendLine("Mode: ${mode.label}")
            appendLine("Style preset: ${style.displayName} (${style.promptDirective})")
            appendLine("Target duration: ${duration.seconds} seconds (${duration.segmentCount} scenes total)")
            appendLine("Generate 1 opening 'basePrompt' (8s) and exactly $continuationCount 'continuationPrompts' (7s each) that continue the same characters, lighting, and setting smoothly.")
        }

        val jsonText = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(userDirective).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        if (jsonText.isBlank()) {
            throw IllegalStateException("Gemini returned an empty storyboard response.")
        }

        val json = JSONObject(jsonText)
        val detected = json.optString("detectedLanguage", language.label)
        val basePrompt = json.getString("basePrompt").trim()
        val continuationsJson = json.getJSONArray("continuationPrompts")
        val continuations = buildList {
            for (i in 0 until continuationsJson.length()) {
                val item = continuationsJson.optString(i).trim()
                if (item.isNotEmpty()) add(item)
            }
        }
        val normalizedContinuations = if (continuations.size >= continuationCount) {
            continuations.take(continuationCount)
        } else {
            continuations + List(continuationCount - continuations.size) {
                "Continue the exact same ${style.displayName.lowercase()} scene smoothly with gentle atmospheric camera motion."
            }
        }
        val styleSummary = json.optString("styleSummary", style.displayName)

        return StoryboardPlan(
            detectedLanguage = detected,
            basePrompt = basePrompt,
            continuationPrompts = normalizedContinuations,
            styleSummary = styleSummary
        )
    }
}
