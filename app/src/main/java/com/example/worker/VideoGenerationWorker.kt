package com.example.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.data.FalApiException
import com.example.data.FalVideoApiClient
import com.example.data.PromptStoryboardService
import com.example.data.SettingsPreferences
import com.example.data.VideoRepository
import com.example.model.GenerationMode
import com.example.model.JobStatus
import com.example.model.VideoDurationOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "VideoGenerationWorker"

class VideoGenerationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val jobId = inputData.getString(KEY_JOB_ID).orEmpty()
        val userId = inputData.getString(KEY_USER_ID).orEmpty()

        if (jobId.isBlank() || userId.isBlank()) {
            Log.e(TAG, "Worker started with missing jobId or userId")
            return@withContext Result.failure()
        }

        val repository = VideoRepository(applicationContext)
        val falClient = FalVideoApiClient()
        val storyboardService = PromptStoryboardService()
        val settingsPrefs = SettingsPreferences(applicationContext)

        var anySegmentRendered = false

        try {
            val jobResult = repository.getVideoJob(userId, jobId)
            val job = jobResult.getOrNull()
                ?: throw IllegalStateException("Video job $jobId could not be loaded.")

            if (job.parsedStatus == JobStatus.COMPLETED) {
                return@withContext Result.success()
            }

            val durationOption = VideoDurationOption.fromSeconds(job.durationSeconds.toInt())
            val totalSegments = durationOption.segmentCount

            // Verify API key up front before calling Gemini or fal.ai
            if (!falClient.isApiKeyConfigured()) {
                throw FalApiException(
                    "FAL_API_KEY is missing. Add your fal.ai key in the AI Studio Secrets panel so VidCraft AI can render real videos.",
                    isConfigError = true
                )
            }

            // Step 1: AI Storyboard Translation & Shot Breakdown via Firebase AI Logic
            repository.updateJobProgress(
                userId = userId,
                jobId = jobId,
                status = JobStatus.ENHANCING,
                progressPercent = 6,
                currentSegment = 0,
                totalSegments = totalSegments,
                statusMessage = "Translating & crafting ${durationOption.seconds}s AI storyboard…",
                estimatedSecondsLeft = durationOption.estimateWaitSeconds
            )

            val storyboard = storyboardService.createStoryboard(
                rawPrompt = job.originalPrompt,
                language = job.parsedLanguage,
                style = job.parsedStyle,
                mode = job.parsedMode,
                duration = durationOption
            )

            repository.updateJobProgress(
                userId = userId,
                jobId = jobId,
                status = JobStatus.GENERATING,
                progressPercent = 12,
                currentSegment = 1,
                totalSegments = totalSegments,
                statusMessage = "Submitting opening scene (1/$totalSegments) to Veo 3.1 queue…",
                estimatedSecondsLeft = durationOption.estimateWaitSeconds - 10,
                enhancedPrompt = storyboard.basePrompt
            )

            // Step 2: Opening 8s segment (Text-to-Video or Image-to-Video)
            val firstSubmission = if (job.parsedMode == GenerationMode.IMAGE_TO_VIDEO) {
                val sourceImageFile = File(repository.getPrivateUploadsDir(), "source_$jobId.jpg")
                val dataUri = falClient.encodeImageFileToDataUri(sourceImageFile)
                falClient.submitImageToVideo(
                    prompt = storyboard.basePrompt,
                    imageDataUri = dataUri,
                    resolution = job.parsedResolution
                )
            } else {
                falClient.submitTextToVideo(
                    prompt = storyboard.basePrompt,
                    resolution = job.parsedResolution
                )
            }

            repository.updateJobProgress(
                userId = userId,
                jobId = jobId,
                status = JobStatus.GENERATING,
                progressPercent = 15,
                currentSegment = 1,
                totalSegments = totalSegments,
                statusMessage = "Scene 1/$totalSegments queued (${firstSubmission.queuePosition?.let { "#$it" } ?: "active"})…",
                estimatedSecondsLeft = durationOption.estimateWaitSeconds - 20,
                falRequestId = firstSubmission.requestId
            )

            var currentVideoUrl = falClient.awaitQueueCompletion(firstSubmission) { progress ->
                val basePct = if (progress.state == "IN_PROGRESS") 20 else 16
                repository.updateJobProgress(
                    userId = userId,
                    jobId = jobId,
                    status = JobStatus.GENERATING,
                    progressPercent = basePct,
                    currentSegment = 1,
                    totalSegments = totalSegments,
                    statusMessage = "Scene 1/$totalSegments: ${progress.detail}",
                    estimatedSecondsLeft = durationOption.estimateWaitSeconds - 30
                )
            }
            anySegmentRendered = true

            // Step 3: Extend scene sequentially to reach 30s (4 segments) or 40s (6 segments)
            val extensions = storyboard.continuationPrompts
            extensions.forEachIndexed { index, continuationPrompt ->
                val segmentNum = index + 2
                val segStartPct = 22 + ((index * 66) / extensions.size)
                val remainingEst = ((totalSegments - segmentNum + 1) * 55).coerceAtLeast(25)

                repository.updateJobProgress(
                    userId = userId,
                    jobId = jobId,
                    status = JobStatus.GENERATING,
                    progressPercent = segStartPct,
                    currentSegment = segmentNum,
                    totalSegments = totalSegments,
                    statusMessage = "Extending scene $segmentNum/$totalSegments (+7s)…",
                    estimatedSecondsLeft = remainingEst,
                    remoteVideoUrl = currentVideoUrl
                )

                val extSubmission = falClient.submitExtendVideo(
                    prompt = continuationPrompt,
                    sourceVideoUrl = currentVideoUrl
                )

                currentVideoUrl = falClient.awaitQueueCompletion(extSubmission) { progress ->
                    val segMidPct = (segStartPct + (44 / extensions.size)).coerceAtMost(88)
                    repository.updateJobProgress(
                        userId = userId,
                        jobId = jobId,
                        status = JobStatus.GENERATING,
                        progressPercent = segMidPct,
                        currentSegment = segmentNum,
                        totalSegments = totalSegments,
                        statusMessage = "Scene $segmentNum/$totalSegments: ${progress.detail}",
                        estimatedSecondsLeft = (remainingEst - 15).coerceAtLeast(15),
                        falRequestId = extSubmission.requestId
                    )
                }
            }

            // Step 4: Download merged MP4 securely to app private storage
            repository.updateJobProgress(
                userId = userId,
                jobId = jobId,
                status = JobStatus.DOWNLOADING,
                progressPercent = 92,
                currentSegment = totalSegments,
                totalSegments = totalSegments,
                statusMessage = "Downloading merged HD MP4 securely…",
                estimatedSecondsLeft = 10,
                remoteVideoUrl = currentVideoUrl
            )

            val localFileName = "vidcraft_${jobId}.mp4"
            val destFile = File(repository.getPrivateVideosDir(), localFileName)
            falClient.downloadVideoToFile(currentVideoUrl, destFile)

            // Optional auto-save to device Movies/VidCraft AI
            val prefs = settingsPrefs.settingsFlow.first()
            if (prefs.autoSaveToGallery) {
                repository.exportVideoToGallery(localFileName, job.parsedStyle.displayName)
            }

            repository.markJobCompleted(
                userId = userId,
                jobId = jobId,
                totalSegments = totalSegments,
                remoteVideoUrl = currentVideoUrl,
                localFileName = localFileName
            )
            repository.incrementCompletedCounter(userId)

            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Video generation worker failed for job $jobId", e)
            if (!anySegmentRendered) {
                // Refund daily app credit when failure occurred before any video segment rendered
                repository.refundDailyCredit(userId)
            }
            repository.markJobFailed(
                userId = userId,
                jobId = jobId,
                errorMessage = e.localizedMessage ?: "Unexpected error during video generation."
            )
            Result.failure()
        }
    }

    companion object {
        const val KEY_JOB_ID = "key_job_id"
        const val KEY_USER_ID = "key_user_id"
    }
}
