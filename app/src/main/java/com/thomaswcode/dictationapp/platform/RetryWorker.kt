package com.thomaswcode.dictationapp.platform

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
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
        val result = graph.orchestrator.retryAutomatically(recordId, last)
        graph.logger.info("Automatic retry of record $recordId (attempt ${runAttemptCount + 1}): $result")
        return if (result == RetryResult.TryLater && !last) Result.retry() else Result.success()
    }

    companion object {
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
