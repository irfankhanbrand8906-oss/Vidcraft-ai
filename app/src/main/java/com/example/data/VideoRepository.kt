package com.example.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.R
import com.example.model.GenerationMode
import com.example.model.JobStatus
import com.example.model.PromptLanguage
import com.example.model.UserQuotaProfile
import com.example.model.VideoDurationOption
import com.example.model.VideoJob
import com.example.model.VideoResolution
import com.example.model.VideoStyle
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.Firebase
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class VideoRepository(
    private val db: FirebaseFirestore,
    context: Context,
    private val auth: FirebaseAuth = Firebase.auth
) {
    private val appContext = context.applicationContext

    constructor(context: Context) : this(
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        context = context.applicationContext
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
    }

    private fun currentUtcDateString(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    fun getPrivateVideosDir(): File =
        File(appContext.filesDir, "videos").apply { mkdirs() }

    fun getPrivateUploadsDir(): File =
        File(appContext.filesDir, "uploads").apply { mkdirs() }

    fun getLocalVideoFile(localFileName: String?): File? {
        if (localFileName.isNullOrBlank()) return null
        val file = File(getPrivateVideosDir(), localFileName)
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    suspend fun copyPickedImageToPrivateStorage(sourceUri: Uri, jobId: String): Result<File> =
        withContext(Dispatchers.IO) {
            try {
                val target = File(getPrivateUploadsDir(), "source_$jobId.jpg")
                appContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                    FileOutputStream(target).use { output ->
                        input.copyTo(output)
                    }
                } ?: error("Unable to read selected image URI.")
                Result.success(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    fun observeUserQuota(userId: String): Flow<UserQuotaProfile?> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Mismatched user ID for quota listener." }
        val docRef = db.collection("users").document(uid)
        emitAll(
            docRef.snapshots()
                .map { snapshot ->
                    if (!snapshot.exists()) null
                    else snapshot.toObject(
                        UserQuotaProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.GET, docRef.path)
                    }
                    throw error
                }
        )
    }

    fun observeVideoJobs(userId: String): Flow<List<VideoJob>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Mismatched user ID for videoJobs listener." }
        val colPath = "users/$uid/videoJobs"
        emitAll(
            db.collection("users").document(uid).collection("videoJobs")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        VideoJob::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, colPath)
                    }
                    throw error
                }
        )
    }

    suspend fun ensureAndRefreshDailyQuota(userId: String, displayName: String): Result<UserQuotaProfile> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch." }
            val today = currentUtcDateString()
            val safeName = displayName.trim().take(100).ifBlank { "Creator" }
            val docRef = db.collection("users").document(uid)
            val snap = docRef.get().await()

            if (!snap.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "displayName" to safeName,
                    "dailyCreditLimit" to 2L,
                    "creditsUsedToday" to 0L,
                    "lastResetDate" to today,
                    "totalVideosGenerated" to 0L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
                Result.success(
                    UserQuotaProfile(
                        id = uid,
                        userId = uid,
                        displayName = safeName,
                        dailyCreditLimit = 2L,
                        creditsUsedToday = 0L,
                        lastResetDate = today,
                        totalVideosGenerated = 0L
                    )
                )
            } else {
                val existing = snap.toObject(
                    UserQuotaProfile::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                ) ?: UserQuotaProfile(id = uid, userId = uid)
                if (existing.lastResetDate != today) {
                    docRef.update(
                        mapOf(
                            "creditsUsedToday" to 0L,
                            "lastResetDate" to today,
                            "displayName" to safeName,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                    Result.success(
                        existing.copy(
                            creditsUsedToday = 0L,
                            lastResetDate = today,
                            displayName = safeName
                        )
                    )
                } else {
                    Result.success(existing)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun consumeDailyCredit(userId: String): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val today = currentUtcDateString()
            val docRef = db.collection("users").document(uid)
            db.runTransaction { tx ->
                val snap = tx.get(docRef)
                val limit = snap.getLong("dailyCreditLimit") ?: 2L
                val lastReset = snap.getString("lastResetDate") ?: today
                val used = if (lastReset != today) 0L else (snap.getLong("creditsUsedToday") ?: 0L)
                if (used >= limit) {
                    throw IllegalStateException("Daily free credit limit ($limit/$limit) reached. Resets tomorrow UTC.")
                }
                tx.update(
                    docRef,
                    mapOf(
                        "creditsUsedToday" to (used + 1L),
                        "lastResetDate" to today,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }.await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun refundDailyCredit(userId: String): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val today = currentUtcDateString()
            val docRef = db.collection("users").document(uid)
            db.runTransaction { tx ->
                val snap = tx.get(docRef)
                val lastReset = snap.getString("lastResetDate") ?: today
                val used = snap.getLong("creditsUsedToday") ?: 0L
                if (lastReset == today && used > 0L) {
                    tx.update(
                        docRef,
                        mapOf(
                            "creditsUsedToday" to (used - 1L),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
            }.await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun incrementCompletedCounter(userId: String): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            db.collection("users").document(uid).update(
                mapOf(
                    "totalVideosGenerated" to FieldValue.increment(1L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun createVideoJob(
        jobId: String,
        userId: String,
        mode: GenerationMode,
        prompt: String,
        language: PromptLanguage,
        style: VideoStyle,
        duration: VideoDurationOption,
        resolution: VideoResolution,
        sourceImageSummary: String?
    ): Result<VideoJob> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val trimmedPrompt = prompt.trim().take(1200)
            require(trimmedPrompt.isNotEmpty()) { "Prompt cannot be empty." }

            val payload = mapOf<String, Any?>(
                "userId" to uid,
                "mode" to mode.name,
                "originalPrompt" to trimmedPrompt,
                "promptLanguage" to language.name,
                "style" to style.name,
                "durationSeconds" to duration.seconds.toLong(),
                "resolution" to resolution.name,
                "status" to JobStatus.QUEUED.name,
                "progressPercent" to 0L,
                "currentSegment" to 0L,
                "totalSegments" to duration.segmentCount.toLong(),
                "statusMessage" to "Queued in background worker",
                "creditsCharged" to 1L,
                "sourceImageSummary" to sourceImageSummary?.take(200),
                "estimatedSecondsLeft" to duration.estimateWaitSeconds.toLong(),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null } as Map<String, Any>

            db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .set(payload)
                .await()

            Result.success(
                VideoJob(
                    id = jobId,
                    userId = uid,
                    mode = mode.name,
                    originalPrompt = trimmedPrompt,
                    promptLanguage = language.name,
                    style = style.name,
                    durationSeconds = duration.seconds.toLong(),
                    resolution = resolution.name,
                    status = JobStatus.QUEUED.name,
                    progressPercent = 0L,
                    currentSegment = 0L,
                    totalSegments = duration.segmentCount.toLong(),
                    statusMessage = "Queued in background worker",
                    creditsCharged = 1L,
                    sourceImageSummary = sourceImageSummary?.take(200),
                    estimatedSecondsLeft = duration.estimateWaitSeconds.toLong()
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun getVideoJob(userId: String, jobId: String): Result<VideoJob?> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val snap = db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .get()
                .await()
            val job = snap.toObject(
                VideoJob::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            Result.success(job)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateJobProgress(
        userId: String,
        jobId: String,
        status: JobStatus,
        progressPercent: Int,
        currentSegment: Int,
        totalSegments: Int,
        statusMessage: String,
        estimatedSecondsLeft: Int? = null,
        enhancedPrompt: String? = null,
        falRequestId: String? = null,
        remoteVideoUrl: String? = null
    ): Result<Unit> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val updates = mutableMapOf<String, Any>(
                "status" to status.name,
                "progressPercent" to progressPercent.coerceIn(0, 100).toLong(),
                "currentSegment" to currentSegment.coerceIn(0, 6).toLong(),
                "totalSegments" to totalSegments.coerceIn(1, 6).toLong(),
                "statusMessage" to statusMessage.take(300),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (estimatedSecondsLeft != null) {
                updates["estimatedSecondsLeft"] = estimatedSecondsLeft.coerceIn(0, 1800).toLong()
            }
            if (!enhancedPrompt.isNullOrBlank()) {
                updates["enhancedPrompt"] = enhancedPrompt.take(2000)
            }
            if (!falRequestId.isNullOrBlank()) {
                updates["falRequestId"] = falRequestId.take(160)
            }
            if (!remoteVideoUrl.isNullOrBlank()) {
                updates["remoteVideoUrl"] = remoteVideoUrl.take(2000)
            }
            db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .update(updates)
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun markJobCompleted(
        userId: String,
        jobId: String,
        totalSegments: Int,
        remoteVideoUrl: String,
        localFileName: String
    ): Result<Unit> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .update(
                    mapOf(
                        "status" to JobStatus.COMPLETED.name,
                        "progressPercent" to 100L,
                        "currentSegment" to totalSegments.toLong(),
                        "totalSegments" to totalSegments.toLong(),
                        "statusMessage" to "Video ready to preview & download",
                        "remoteVideoUrl" to remoteVideoUrl.take(2000),
                        "localFileName" to localFileName.take(200),
                        "estimatedSecondsLeft" to 0L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun markJobFailed(
        userId: String,
        jobId: String,
        errorMessage: String
    ): Result<Unit> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val safeMsg = errorMessage.trim().take(500).ifBlank { "Video generation failed." }
            db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .update(
                    mapOf(
                        "status" to JobStatus.FAILED.name,
                        "statusMessage" to "Generation failed — tap Retry",
                        "errorMessage" to safeMsg,
                        "estimatedSecondsLeft" to 0L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun resetJobForRetry(userId: String, jobId: String, durationSeconds: Int): Result<Unit> {
        val docPath = "users/$userId/videoJobs/$jobId"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val durationOption = VideoDurationOption.fromSeconds(durationSeconds)
            db.collection("users").document(uid)
                .collection("videoJobs").document(jobId)
                .update(
                    mapOf(
                        "status" to JobStatus.QUEUED.name,
                        "progressPercent" to 0L,
                        "currentSegment" to 0L,
                        "totalSegments" to durationOption.segmentCount.toLong(),
                        "statusMessage" to "Re-queued for retry",
                        "errorMessage" to "",
                        "estimatedSecondsLeft" to durationOption.estimateWaitSeconds.toLong(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteVideoJob(userId: String, job: VideoJob): Result<Unit> {
        val docPath = "users/$userId/videoJobs/${job.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            db.collection("users").document(uid)
                .collection("videoJobs").document(job.id)
                .delete()
                .await()
            getLocalVideoFile(job.localFileName)?.delete()
            File(getPrivateUploadsDir(), "source_${job.id}.jpg").delete()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun exportVideoToGallery(localFileName: String, displayTitle: String): Result<Uri> =
        withContext(Dispatchers.IO) {
            try {
                val sourceFile = getLocalVideoFile(localFileName)
                    ?: throw IllegalStateException("Local video file not found. Try regenerating or re-downloading.")
                val safeName = "VidCraft_${displayTitle.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)}_${System.currentTimeMillis()}.mp4"
                val resolver = appContext.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VidCraft AI")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                }
                val itemUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Unable to create MediaStore video entry.")

                resolver.openOutputStream(itemUri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IllegalStateException("Unable to open gallery output stream.")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, doneValues, null, null)
                }
                Result.success(itemUri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
}
