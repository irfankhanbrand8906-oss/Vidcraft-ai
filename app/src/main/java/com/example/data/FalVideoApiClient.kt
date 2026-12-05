package com.example.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.model.VideoResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

private const val TAG = "FalVideoApiClient"
private const val FAL_QUEUE_BASE = "https://queue.fal.run"
private const val MODEL_TEXT_TO_VIDEO = "fal-ai/veo3.1/fast"
private const val MODEL_IMAGE_TO_VIDEO = "fal-ai/veo3.1/fast/image-to-video"
private const val MODEL_EXTEND_VIDEO = "fal-ai/veo3.1/fast/extend-video"
private const val PLACEHOLDER_KEY = "YOUR_FAL_API_KEY"

class FalApiException(
    message: String,
    val httpCode: Int? = null,
    val isConfigError: Boolean = false
) : Exception(message)

data class FalQueueSubmission(
    val requestId: String,
    val statusUrl: String,
    val responseUrl: String,
    val cancelUrl: String?,
    val queuePosition: Int?
)

data class FalQueueProgress(
    val state: String,
    val queuePosition: Int?,
    val detail: String
)

class FalVideoApiClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun isApiKeyConfigured(): Boolean {
        val key = BuildConfig.FAL_API_KEY.trim()
        return key.isNotEmpty() && key != PLACEHOLDER_KEY && !key.startsWith("YOUR_")
    }

    private fun requireApiKey(): String {
        val key = BuildConfig.FAL_API_KEY.trim()
        if (key.isEmpty() || key == PLACEHOLDER_KEY || key.startsWith("YOUR_")) {
            throw FalApiException(
                message = "Missing FAL_API_KEY. Add a valid fal.ai API key in the AI Studio Secrets panel to generate real videos.",
                isConfigError = true
            )
        }
        return key
    }

    suspend fun submitTextToVideo(
        prompt: String,
        resolution: VideoResolution
    ): FalQueueSubmission = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("prompt", prompt)
            put("aspect_ratio", "16:9")
            put("resolution", resolution.apiValue)
            put("duration", "8s")
            put("generate_audio", true)
        }
        submitToQueue(MODEL_TEXT_TO_VIDEO, payload)
    }

    suspend fun submitImageToVideo(
        prompt: String,
        imageDataUri: String,
        resolution: VideoResolution
    ): FalQueueSubmission = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("prompt", prompt)
            put("image_url", imageDataUri)
            put("aspect_ratio", "16:9")
            put("resolution", resolution.apiValue)
            put("duration", "8s")
            put("generate_audio", true)
        }
        submitToQueue(MODEL_IMAGE_TO_VIDEO, payload)
    }

    suspend fun submitExtendVideo(
        prompt: String,
        sourceVideoUrl: String
    ): FalQueueSubmission = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("prompt", prompt)
            put("video_url", sourceVideoUrl)
            put("aspect_ratio", "auto")
        }
        submitToQueue(MODEL_EXTEND_VIDEO, payload)
    }

    private fun submitToQueue(
        modelPath: String,
        payload: JSONObject
    ): FalQueueSubmission {
        val apiKey = requireApiKey()
        val request = Request.Builder()
            .url("$FAL_QUEUE_BASE/$modelPath")
            .header("Authorization", "Key $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, rawBody)
            }
            val json = JSONObject(rawBody)
            val requestId = json.getString("request_id")
            val statusUrl = json.optString("status_url")
                .ifBlank { "$FAL_QUEUE_BASE/$modelPath/requests/$requestId/status" }
            val responseUrl = json.optString("response_url")
                .ifBlank { "$FAL_QUEUE_BASE/$modelPath/requests/$requestId" }
            val cancelUrl = json.optString("cancel_url").ifBlank { null }
            val queuePos = if (json.has("queue_position") && !json.isNull("queue_position")) {
                json.optInt("queue_position")
            } else null

            return FalQueueSubmission(
                requestId = requestId,
                statusUrl = statusUrl,
                responseUrl = responseUrl,
                cancelUrl = cancelUrl,
                queuePosition = queuePos
            )
        }
    }

    suspend fun awaitQueueCompletion(
        submission: FalQueueSubmission,
        onStatusUpdate: suspend (FalQueueProgress) -> Unit
    ): String {
        val apiKey = requireApiKey()
        var attempt = 0
        var consecutiveTransientErrors = 0
        val maxAttempts = 120 // ~10 minutes with adaptive backoff

        while (attempt < maxAttempts) {
            coroutineContext.ensureActive()
            attempt++

            val pollResult = withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(submission.statusUrl)
                    .header("Authorization", "Key $apiKey")
                    .get()
                    .build()
                try {
                    httpClient.newCall(request).execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            if (response.code in listOf(429, 502, 503, 504)) {
                                return@withContext PollOutcome.Transient("HTTP ${response.code}")
                            }
                            throw mapHttpError(response.code, body)
                        }
                        PollOutcome.Success(JSONObject(body))
                    }
                } catch (e: IOException) {
                    PollOutcome.Transient(e.message ?: "Network error")
                }
            }

            when (pollResult) {
                is PollOutcome.Transient -> {
                    consecutiveTransientErrors++
                    if (consecutiveTransientErrors > 6) {
                        throw FalApiException(
                            "Lost connection while polling video queue: ${pollResult.reason}"
                        )
                    }
                    onStatusUpdate(
                        FalQueueProgress(
                            state = "RETRYING_POLL",
                            queuePosition = null,
                            detail = "Network hiccup (${pollResult.reason}), retrying poll…"
                        )
                    )
                }
                is PollOutcome.Success -> {
                    consecutiveTransientErrors = 0
                    val statusJson = pollResult.json
                    val status = statusJson.optString("status", "IN_QUEUE").uppercase()
                    val queuePos = if (statusJson.has("queue_position") && !statusJson.isNull("queue_position")) {
                        statusJson.optInt("queue_position")
                    } else null

                    when (status) {
                        "COMPLETED" -> {
                            onStatusUpdate(
                                FalQueueProgress(
                                    state = "COMPLETED",
                                    queuePosition = 0,
                                    detail = "Segment rendered, fetching output…"
                                )
                            )
                            return fetchResultVideoUrl(submission.responseUrl, apiKey)
                        }
                        "FAILED", "ERROR", "CANCELLED" -> {
                            val errDetail = statusJson.optString("error")
                                .ifBlank { statusJson.optString("detail", "Render failed on fal.ai queue") }
                            throw FalApiException("Video generation failed: $errDetail")
                        }
                        "IN_PROGRESS" -> {
                            onStatusUpdate(
                                FalQueueProgress(
                                    state = "IN_PROGRESS",
                                    queuePosition = 0,
                                    detail = "Rendering video frames on GPU…"
                                )
                            )
                        }
                        else -> {
                            val posText = if (queuePos != null) " (Queue #$queuePos)" else ""
                            onStatusUpdate(
                                FalQueueProgress(
                                    state = status,
                                    queuePosition = queuePos,
                                    detail = "Waiting in fal.ai queue$posText…"
                                )
                            )
                        }
                    }
                }
            }

            val delayMs = when {
                attempt <= 4 -> 3_000L
                attempt <= 16 -> 5_000L
                else -> 7_000L
            }
            delay(delayMs)
        }

        throw FalApiException("Video generation timed out waiting in queue. Please retry this job.")
    }

    private suspend fun fetchResultVideoUrl(
        responseUrl: String,
        apiKey: String
    ): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(responseUrl)
            .header("Authorization", "Key $apiKey")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, raw)
            }
            val json = JSONObject(raw)
            val videoObj = json.optJSONObject("video")
                ?: throw FalApiException("API completed without returning a video object.")
            val url = videoObj.optString("url")
            if (url.isBlank()) {
                throw FalApiException("API returned an empty video download URL.")
            }
            url
        }
    }

    suspend fun downloadVideoToFile(
        videoUrl: String,
        destinationFile: File
    ): File = withContext(Dispatchers.IO) {
        destinationFile.parentFile?.mkdirs()
        val tempFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
        val request = Request.Builder().url(videoUrl).get().build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw FalApiException(
                        "Failed to download generated MP4 (HTTP ${response.code})",
                        httpCode = response.code
                    )
                }
                val body = response.body
                    ?: throw FalApiException("Empty download body from video server.")
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
            }
            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            if (!tempFile.renameTo(destinationFile)) {
                tempFile.copyTo(destinationFile, overwrite = true)
                tempFile.delete()
            }
            destinationFile
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    suspend fun encodeImageFileToDataUri(imageFile: File): String = withContext(Dispatchers.IO) {
        if (!imageFile.exists()) {
            throw FalApiException("Uploaded start image file could not be found.")
        }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imageFile.absolutePath, boundsOpts)
        val maxDim = 1280
        var sampleSize = 1
        while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath, decodeOpts)
            ?: throw FalApiException("Unable to decode selected image.")

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 86, baos)
        bitmap.recycle()
        val encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        "data:image/jpeg;base64,$encoded"
    }

    private fun mapHttpError(code: Int, rawBody: String): FalApiException {
        val parsedMessage = try {
            val obj = JSONObject(rawBody)
            obj.optString("detail")
                .ifBlank { obj.optString("message") }
                .ifBlank { obj.optString("error") }
        } catch (_: Exception) {
            ""
        }
        Log.e(TAG, "fal.ai HTTP $code: $rawBody")
        val humanMessage = when (code) {
            401, 403 -> "Invalid or unauthorized FAL_API_KEY. Verify your key in the AI Studio Secrets panel."
            402 -> "Your fal.ai account has insufficient balance. Veo 3.1 bills per second of generated video."
            422 -> parsedMessage.ifBlank { "Prompt or image rejected by video API validation (HTTP 422)." }
            429 -> "Rate limit reached on fal.ai queue (HTTP 429). Please retry in a moment."
            in 500..599 -> "fal.ai video server is temporarily unavailable (HTTP $code). Please retry."
            else -> parsedMessage.ifBlank { "Video API returned HTTP $code." }
        }
        return FalApiException(humanMessage, httpCode = code)
    }

    private sealed interface PollOutcome {
        data class Success(val json: JSONObject) : PollOutcome
        data class Transient(val reason: String) : PollOutcome
    }
}
