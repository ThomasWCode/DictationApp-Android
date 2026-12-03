package com.thomaswcode.dictationapp.platform

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.thomaswcode.dictationapp.DictationApp
import com.thomaswcode.dictationapp.core.session.RetryResult
import java.util.concurrent.TimeUnit

/**
 * Transcribes a dictation the network let down again, by itself, once the phone is online: the same as Retry in
 * History, its text put on the clipboard with a toast. A WorkManager job, as Android cuts a background app's network
 * and only a job is sure to run when it comes back; it outlives the process, so a restart does not lose it. Tried again
 * with a growing delay while busy or offline, up to [MAX_ATTEMPTS] times.
 */
class RetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val recordId = inputData.getLong(KEY_RECORD, -1)
        if (recordId < 0) return Result.failure()
        val graph = (applicationContext as DictationApp).graph
        val last = runAttemptCount + 1 >= MAX_ATTEMPTS
        // A retry streams the recording at real time, and WorkManager stops an ordinary job after ten minutes: as a
        // foreground job (a quiet notification) it may run as long as the recording. Should Android refuse that from the
        // background, the job runs as an ordinary one; stopped at the limit, WorkManager runs it again later, its attempt
        // count kept, and the record stays Failed until a retry finishes.
        try {
            setForeground(foregroundInfo())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            graph.logger.info("Automatic retry of record $recordId runs as an ordinary job: ${e.javaClass.simpleName}")
        }

        val result = graph.orchestrator.retryAutomatically(recordId, last)
        graph.logger.info("Automatic retry of record $recordId (attempt ${runAttemptCount + 1}): $result")
        return if (result == RetryResult.TryLater && !last) Result.retry() else Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Saved dictations", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Transcribing a saved dictation")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val CHANNEL = "saved-dictations"
        private const val NOTIFICATION_ID = 4101
        private const val KEY_RECORD = "record"
        const val MAX_ATTEMPTS = 8

        /** One job per dictation, waiting for a network connection. */
        fun schedule(context: Context, recordId: Long) {
            val request = OneTimeWorkRequestBuilder<RetryWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_RECORD to recordId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("retry-$recordId", ExistingWorkPolicy.KEEP, request)
        }

        /** The dictation is being deleted: its retry must not run. */
        fun cancel(context: Context, recordId: Long) {
            WorkManager.getInstance(context).cancelUniqueWork("retry-$recordId")
        }
    }
}
