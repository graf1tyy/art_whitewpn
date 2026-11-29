package io.nekohasekai.sfa.artvpn

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

class ArtReleaseCheckWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val update = ArtReleaseUpdater.findAvailableUpdate(applicationContext)
        if (update != null) ArtReleaseUpdater.notifyIfAvailable(applicationContext, update)
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("ART-UPDATE", "Background release check failed: ${error.message}", error)
        Result.retry()
    }
}
