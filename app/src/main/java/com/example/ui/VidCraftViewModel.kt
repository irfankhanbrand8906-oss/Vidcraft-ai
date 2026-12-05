package com.example.ui

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppSettings
import com.example.data.FalVideoApiClient
import com.example.data.PromptStoryboardService
import com.example.data.SettingsPreferences
import com.example.data.VideoRepository
import com.example.model.GenerationMode
import com.example.model.JobStatus
import com.example.model.PromptLanguage
import com.example.model.StoryboardPlan
import com.example.model.UserQuotaProfile
import com.example.model.VideoDurationOption
import com.example.model.VideoJob
import com.example.model.VideoResolution
import com.example.model.VideoStyle
import com.example.worker.VideoQueueManager
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

private const val TAG = "VidCraftViewModel"

sealed interface QuotaUiState {
    data object Loading : QuotaUiState
    data class Ready(val profile: UserQuotaProfile) : QuotaUiState
    data class Error(val message: String) : QuotaUiState
}

sealed interface JobsUiState {
    data object Loading : JobsUiState
    data class Ready(val jobs: List<VideoJob>) : JobsUiState
    data class Error(val message: String) : JobsUiState
}

data class ComposerState(
    val mode: GenerationMode = GenerationMode.TEXT_TO_VIDEO,
    val prompt: String = "",
    val language: PromptLanguage = PromptLanguage.EN,
    val style: VideoStyle = VideoStyle.CINEMATIC,
    val duration: VideoDurationOption = VideoDurationOption.THIRTY_SECONDS,
    val resolution: VideoResolution = VideoResolution.HD_1080P,
    val pickedImageUri: Uri? = null,
    val isPreviewingStoryboard: Boolean = false,
    val storyboardPreview: StoryboardPlan? = null,
    val isSubmitting: Boolean = false,
    val feedbackMessage: String? = null,
    val isFeedbackError: Boolean = false
)

class VidCraftViewModel(
    private val repository: VideoRepository,
    private val queueManager: VideoQueueManager,
    private val storyboardService: PromptStoryboardService,
    private val settingsPrefs: SettingsPreferences,
    private val falClient: FalVideoApiClient,
    val currentUserId: String,
    val userDisplayName: String,
    val userEmail: String
) : ViewModel() {

    val isFalKeyConfigured: Boolean = falClient.isApiKeyConfigured()

    private val _composerState = MutableStateFlow(ComposerState())
    val composerState: StateFlow<ComposerState> = _composerState.asStateFlow()

    val settings: StateFlow<AppSettings> = settingsPrefs.settingsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = AppSettings()
        )

    val quotaState: StateFlow<QuotaUiState> = repository.observeUserQuota(currentUserId)
        .map<UserQuotaProfile?, QuotaUiState> { profile ->
            QuotaUiState.Ready(
                profile ?: UserQuotaProfile(
                    id = currentUserId,
                    userId = currentUserId,
                    displayName = userDisplayName,
                    dailyCreditLimit = 2L,
                    creditsUsedToday = 0L
                )
            )
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val root = firestoreError ?: error
            Log.w(TAG, "Error observing quota", root)
            emit(QuotaUiState.Error(root.localizedMessage ?: "Unable to load daily credits."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = QuotaUiState.Loading
        )

    val jobsState: StateFlow<JobsUiState> = repository.observeVideoJobs(currentUserId)
        .map<List<VideoJob>, JobsUiState> { JobsUiState.Ready(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val root = firestoreError ?: error
            Log.w(TAG, "Error observing video jobs", root)
            emit(JobsUiState.Error(root.localizedMessage ?: "Unable to load video history."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = JobsUiState.Loading
        )

    init {
        viewModelScope.launch {
            repository.ensureAndRefreshDailyQuota(currentUserId, userDisplayName)
            settingsPrefs.settingsFlow.collect { saved ->
                _composerState.update { current ->
                    if (current.prompt.isBlank()) {
                        current.copy(
                            language = saved.preferredLanguage,
                            duration = saved.defaultDuration,
                            resolution = saved.defaultResolution
                        )
                    } else current
                }
            }
        }
    }

    fun setMode(mode: GenerationMode) {
        _composerState.update { it.copy(mode = mode, feedbackMessage = null) }
    }

    fun setPrompt(prompt: String) {
        val detectedUrdu = prompt.any { it in '\u0600'..'\u06FF' }
        _composerState.update {
            it.copy(
                prompt = prompt,
                language = if (detectedUrdu) PromptLanguage.UR else it.language,
                storyboardPreview = null,
                feedbackMessage = null
            )
        }
    }

    fun setLanguage(language: PromptLanguage) {
        _composerState.update { it.copy(language = language, feedbackMessage = null) }
    }

    fun setStyle(style: VideoStyle) {
        _composerState.update { it.copy(style = style, storyboardPreview = null) }
    }

    fun setDuration(duration: VideoDurationOption) {
        _composerState.update { it.copy(duration = duration, storyboardPreview = null) }
    }

    fun setResolution(resolution: VideoResolution) {
        _composerState.update { it.copy(resolution = resolution) }
    }

    fun setPickedImageUri(uri: Uri?) {
        _composerState.update {
            it.copy(
                pickedImageUri = uri,
                mode = if (uri != null) GenerationMode.IMAGE_TO_VIDEO else it.mode,
                feedbackMessage = null
            )
        }
    }

    fun clearFeedback() {
        _composerState.update { it.copy(feedbackMessage = null, isFeedbackError = false) }
    }

    fun previewStoryboard() {
        val state = _composerState.value
        val promptText = state.prompt.trim()
        if (promptText.length < 3) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "Enter a prompt in English or Urdu first to generate an AI storyboard.",
                    isFeedbackError = true
                )
            }
            return
        }
        viewModelScope.launch {
            _composerState.update {
                it.copy(isPreviewingStoryboard = true, feedbackMessage = null)
            }
            try {
                val plan = storyboardService.createStoryboard(
                    rawPrompt = promptText,
                    language = state.language,
                    style = state.style,
                    mode = state.mode,
                    duration = state.duration
                )
                _composerState.update {
                    it.copy(
                        isPreviewingStoryboard = false,
                        storyboardPreview = plan,
                        feedbackMessage = "AI Storyboard ready (${plan.continuationPrompts.size + 1} scenes).",
                        isFeedbackError = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Storyboard preview failed", e)
                _composerState.update {
                    it.copy(
                        isPreviewingStoryboard = false,
                        feedbackMessage = e.localizedMessage ?: "AI storyboard preview failed.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun submitVideoJob() {
        val state = _composerState.value
        val trimmedPrompt = state.prompt.trim()
        if (trimmedPrompt.isEmpty()) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "Please enter a prompt in English or Urdu.",
                    isFeedbackError = true
                )
            }
            return
        }
        if (state.mode == GenerationMode.IMAGE_TO_VIDEO && state.pickedImageUri == null) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "Upload a starting image for Image-to-Video mode.",
                    isFeedbackError = true
                )
            }
            return
        }
        if (!isFalKeyConfigured) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "FAL_API_KEY is not configured. Add your fal.ai key in the AI Studio Secrets panel to render real videos.",
                    isFeedbackError = true
                )
            }
            return
        }

        viewModelScope.launch {
            _composerState.update { it.copy(isSubmitting = true, feedbackMessage = null) }
            try {
                // Ensure daily quota exists and is refreshed for today's UTC date
                repository.ensureAndRefreshDailyQuota(currentUserId, userDisplayName)
                    .getOrThrow()

                val jobId = "job_${UUID.randomUUID().toString().replace("-", "").take(16)}"

                if (state.mode == GenerationMode.IMAGE_TO_VIDEO) {
                    val uri = state.pickedImageUri!!
                    repository.copyPickedImageToPrivateStorage(uri, jobId).getOrThrow()
                }

                // Charge 1 daily free app credit (rolled back automatically if job creation fails)
                repository.consumeDailyCredit(currentUserId).getOrThrow()

                val createRes = repository.createVideoJob(
                    jobId = jobId,
                    userId = currentUserId,
                    mode = state.mode,
                    prompt = trimmedPrompt,
                    language = state.language,
                    style = state.style,
                    duration = state.duration,
                    resolution = state.resolution,
                    sourceImageSummary = if (state.mode == GenerationMode.IMAGE_TO_VIDEO) {
                        "Reference frame attached"
                    } else null
                )

                if (createRes.isFailure) {
                    repository.refundDailyCredit(currentUserId)
                    throw createRes.exceptionOrNull()
                        ?: IllegalStateException("Failed to enqueue job.")
                }

                queueManager.enqueueJob(currentUserId, jobId)

                _composerState.update {
                    it.copy(
                        isSubmitting = false,
                        prompt = "",
                        pickedImageUri = null,
                        storyboardPreview = null,
                        feedbackMessage = "Video queued in background! Track progress below or in History.",
                        isFeedbackError = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to submit video job", e)
                _composerState.update {
                    it.copy(
                        isSubmitting = false,
                        feedbackMessage = e.localizedMessage ?: "Failed to queue video generation.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun retryJob(job: VideoJob) {
        if (job.parsedStatus != JobStatus.FAILED) return
        if (!isFalKeyConfigured) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "FAL_API_KEY is missing in AI Studio Secrets. Add it before retrying.",
                    isFeedbackError = true
                )
            }
            return
        }
        viewModelScope.launch {
            try {
                repository.ensureAndRefreshDailyQuota(currentUserId, userDisplayName).getOrThrow()
                repository.resetJobForRetry(currentUserId, job.id, job.durationSeconds.toInt())
                    .getOrThrow()
                queueManager.enqueueJob(currentUserId, job.id)
                _composerState.update {
                    it.copy(
                        feedbackMessage = "Job re-queued in background.",
                        isFeedbackError = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _composerState.update {
                    it.copy(
                        feedbackMessage = e.localizedMessage ?: "Unable to retry job.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun deleteJob(job: VideoJob) {
        viewModelScope.launch {
            if (job.isActive) {
                queueManager.cancelJob(job.id)
            }
            val result = repository.deleteVideoJob(currentUserId, job)
            if (result.isFailure) {
                _composerState.update {
                    it.copy(
                        feedbackMessage = result.exceptionOrNull()?.localizedMessage
                            ?: "Unable to delete job.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun exportToGallery(job: VideoJob) {
        val localName = job.localFileName
        if (localName.isNullOrBlank()) {
            _composerState.update {
                it.copy(
                    feedbackMessage = "Local MP4 file is not ready yet.",
                    isFeedbackError = true
                )
            }
            return
        }
        viewModelScope.launch {
            val res = repository.exportVideoToGallery(localName, job.parsedStyle.displayName)
            res.onSuccess {
                _composerState.update {
                    it.copy(
                        feedbackMessage = "Saved HD video to Movies/VidCraft AI!",
                        isFeedbackError = false
                    )
                }
            }.onFailure { err ->
                _composerState.update {
                    it.copy(
                        feedbackMessage = err.localizedMessage ?: "Failed to save to Gallery.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun getPlayableVideoFile(job: VideoJob): File? =
        repository.getLocalVideoFile(job.localFileName)

    fun updatePreferredLanguage(language: PromptLanguage) {
        viewModelScope.launch { settingsPrefs.setPreferredLanguage(language) }
    }

    fun updateDefaultDuration(duration: VideoDurationOption) {
        viewModelScope.launch { settingsPrefs.setDefaultDuration(duration) }
    }

    fun updateDefaultResolution(resolution: VideoResolution) {
        viewModelScope.launch { settingsPrefs.setDefaultResolution(resolution) }
    }

    fun updateAutoSave(enabled: Boolean) {
        viewModelScope.launch { settingsPrefs.setAutoSaveToGallery(enabled) }
    }
}
