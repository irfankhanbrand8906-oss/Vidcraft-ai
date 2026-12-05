package com.example.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

class VideoQueueManager(context: Context) {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    fun enqueueJob(userId: String, jobId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<VideoGenerationWorker>()
            .setConstraints(constraints)
            .setInputData(
                workDataOf(
                    VideoGenerationWorker.KEY_USER_ID to userId,
                    VideoGenerationWorker.KEY_JOB_ID to jobId
                )
            )
            .addTag("vidcraft_job_$jobId")
            .build()

        workManager.enqueueUniqueWork(
            "vidcraft_work_$jobId",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelJob(jobId: String) {
        workManager.cancelUniqueWork("vidcraft_work_$jobId")
    }
}
