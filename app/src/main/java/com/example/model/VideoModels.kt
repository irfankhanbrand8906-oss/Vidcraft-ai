package com.example.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class GenerationMode(val label: String, val labelUrdu: String) {
    TEXT_TO_VIDEO("Text to Video", "متن سے ویڈیو"),
    IMAGE_TO_VIDEO("Image to Video", "تصویر سے ویڈیو");

    companion object {
        fun fromRaw(raw: String?): GenerationMode =
            entries.firstOrNull { it.name == raw } ?: TEXT_TO_VIDEO
    }
}

enum class PromptLanguage(val label: String, val nativeLabel: String) {
    EN("English", "English"),
    UR("Urdu", "اردو");

    companion object {
        fun fromRaw(raw: String?): PromptLanguage =
            entries.firstOrNull { it.name == raw } ?: EN
    }
}

enum class VideoStyle(
    val displayName: String,
    val urduName: String,
    val promptDirective: String
) {
    CINEMATIC(
        displayName = "Cinematic",
        urduName = "سنیماٹک",
        promptDirective = "cinematic 35mm film look, dramatic anamorphic lighting, shallow depth of field, smooth dolly camera motion, rich color grading"
    ),
    REALISTIC(
        displayName = "Realistic",
        urduName = "حقیقی",
        promptDirective = "photorealistic 4K live-action footage, natural daylight physics, authentic textures, lifelike motion, crisp optical clarity"
    ),
    CARTOON(
        displayName = "Cartoon",
        urduName = "کارٹون",
        promptDirective = "vibrant stylized 2D/3D cartoon art, expressive character silhouette, bold clean outlines, lively saturated colors, playful motion"
    ),
    NATURE(
        displayName = "Nature",
        urduName = "قدرت",
        promptDirective = "National Geographic documentary cinematography, sweeping aerial nature vista, golden hour sunlight, serene atmospheric mist, organic motion"
    ),
    ANIMATION(
        displayName = "Animation",
        urduName = "اینیمیشن",
        promptDirective = "high-end stylized 3D CGI animated film aesthetic, volumetric soft illumination, fluid frame motion, lush stylized environment"
    );

    companion object {
        fun fromRaw(raw: String?): VideoStyle =
            entries.firstOrNull { it.name == raw } ?: CINEMATIC
    }
}

enum class VideoDurationOption(
    val seconds: Int,
    val segmentCount: Int,
    val approxLabel: String,
    val estimateWaitSeconds: Int
) {
    THIRTY_SECONDS(
        seconds = 30,
        segmentCount = 4,
        approxLabel = "30s (4 scenes)",
        estimateWaitSeconds = 240
    ),
    FORTY_SECONDS(
        seconds = 40,
        segmentCount = 6,
        approxLabel = "40s (6 scenes)",
        estimateWaitSeconds = 360
    );

    companion object {
        fun fromSeconds(seconds: Int): VideoDurationOption =
            entries.firstOrNull { it.seconds == seconds } ?: THIRTY_SECONDS
    }
}

enum class VideoResolution(
    val apiValue: String,
    val displayLabel: String
) {
    HD_1080P("1080p", "HD 1080p"),
    STANDARD_720P("720p", "720p");

    companion object {
        fun fromRaw(raw: String?): VideoResolution =
            entries.firstOrNull { it.name == raw } ?: HD_1080P
    }
}

enum class JobStatus(val displayLabel: String) {
    QUEUED("Queued"),
    ENHANCING("AI Storyboard"),
    GENERATING("Rendering"),
    DOWNLOADING("Saving MP4"),
    COMPLETED("Completed"),
    FAILED("Failed");

    companion object {
        fun fromRaw(raw: String?): JobStatus =
            entries.firstOrNull { it.name == raw } ?: QUEUED
    }
}

@Keep
@IgnoreExtraProperties
data class UserQuotaProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val dailyCreditLimit: Long = 2L,
    val creditsUsedToday: Long = 0L,
    val lastResetDate: String = "",
    val totalVideosGenerated: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val remainingCredits: Int
        get() = (dailyCreditLimit - creditsUsedToday).coerceAtLeast(0L).toInt()
}

@Keep
@IgnoreExtraProperties
data class VideoJob(
    @DocumentId val id: String = "",
    val userId: String = "",
    val mode: String = GenerationMode.TEXT_TO_VIDEO.name,
    val originalPrompt: String = "",
    val promptLanguage: String = PromptLanguage.EN.name,
    val style: String = VideoStyle.CINEMATIC.name,
    val durationSeconds: Long = 30L,
    val resolution: String = VideoResolution.HD_1080P.name,
    val status: String = JobStatus.QUEUED.name,
    val progressPercent: Long = 0L,
    val currentSegment: Long = 0L,
    val totalSegments: Long = 4L,
    val statusMessage: String = "",
    val creditsCharged: Long = 1L,
    val enhancedPrompt: String? = null,
    val falRequestId: String? = null,
    val remoteVideoUrl: String? = null,
    val localFileName: String? = null,
    val sourceImageSummary: String? = null,
    val estimatedSecondsLeft: Long? = null,
    val errorMessage: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val parsedMode: GenerationMode get() = GenerationMode.fromRaw(mode)
    val parsedLanguage: PromptLanguage get() = PromptLanguage.fromRaw(promptLanguage)
    val parsedStyle: VideoStyle get() = VideoStyle.fromRaw(style)
    val parsedResolution: VideoResolution get() = VideoResolution.fromRaw(resolution)
    val parsedStatus: JobStatus get() = JobStatus.fromRaw(status)
    val isActive: Boolean
        get() = parsedStatus in setOf(
            JobStatus.QUEUED,
            JobStatus.ENHANCING,
            JobStatus.GENERATING,
            JobStatus.DOWNLOADING
        )
}

data class StoryboardPlan(
    val detectedLanguage: String,
    val basePrompt: String,
    val continuationPrompts: List<String>,
    val styleSummary: String
)
