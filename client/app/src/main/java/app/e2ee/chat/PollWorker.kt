package app.e2ee.chat

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Power-saver mode: no persistent connection at all, just a 15 minute drain of
 * the relay queue. This is the lowest-energy setting the app offers; messages
 * arrive late, by design.
 */
class PollWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val engine = EngineProvider.get(applicationContext)
        if (!engine.vault.isRegistered) return Result.success()
        engine.appVisible = false
        engine.pollNow()
        return Result.success()
    }

    companion object {
        private const val NAME = "miyu-poll"

        fun enable(context: Context) {
            val request = PeriodicWorkRequestBuilder<PollWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun disable(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}
