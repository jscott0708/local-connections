package org.ims.runlogger

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.*
import org.ims.runlogger.core.SyncEngine
import org.ims.runlogger.core.SyncReport
import org.ims.runlogger.core.SyncState
import java.io.File
import java.util.concurrent.TimeUnit

/** Uploads new runs to the IMS server, only when on Wi-Fi and the server answers. Runs after Stop, on app start, and every 15 minutes. */
class SyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val s = Settings(applicationContext)
        if (s.raceMode || RecordingService.isRecording) return Result.success()   // never compete with a run
        if (!onWifi(applicationContext)) return Result.success()
        val dir = Storage.runsDir(applicationContext)
        val state = SyncState(File(dir, "sync-state.json"))
        val engine = SyncEngine(HttpTransport(s), state, s.pin, s.keepDays) { System.currentTimeMillis() }
        val report = try { engine.run(dir, skip = RecordingService.activeFiles()) } catch (e: Exception) { return Result.success() }
        when (report.outcome) {
            SyncReport.Outcome.NOT_AT_HOME -> { /* silent */ }
            else -> { s.lastSyncMessage = report.message; if (report.outcome == SyncReport.Outcome.DONE) s.lastSync = System.currentTimeMillis() }
        }
        return Result.success()
    }

    companion object {
        fun onWifi(ctx: Context): Boolean {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
        fun schedulePeriodic(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("ims-sync", ExistingPeriodicWorkPolicy.KEEP, req)
        }
        fun syncNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork("ims-sync-now", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<SyncWorker>().build())
        }
    }
}
