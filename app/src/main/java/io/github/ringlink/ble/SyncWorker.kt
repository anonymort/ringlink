package io.github.ringlink.ble

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.ringlink.L
import io.github.ringlink.data.CollectionPolicy
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** A safety check. The running service handles the chosen cadence and sleep boundaries.
 * Never restart a foreground service from periodic work or retry indefinitely on a paused app. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!CollectionPolicy(applicationContext).canCollect()) return Result.success()
        val service = RingService.instance
        if (service == null) {
            RecoveryNotice.show(applicationContext)
            return Result.success()
        }
        return try {
            service.syncAll(force = false)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            L.e("periodic sync failed", t)
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val NAME = "ringlink-periodic-sync"

        fun schedule(context: Context) {
            val policy = CollectionPolicy(context)
            val manager = WorkManager.getInstance(context)
            if (!policy.canConnect()) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequest.Builder(SyncWorker::class.java, policy.intervalMs(), TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setInitialDelay(30, TimeUnit.MINUTES)
                .build()
            manager.enqueueUniquePeriodicWork(
                NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
