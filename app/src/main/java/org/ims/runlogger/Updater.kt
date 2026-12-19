package org.ims.runlogger

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import org.ims.runlogger.core.Hash
import org.ims.runlogger.core.Json
import org.ims.runlogger.core.lng
import org.ims.runlogger.core.str
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update from the GitHub build. This is the ONE place the app talks to the internet (besides the home server):
 * it fetches version.json and the APK from the repo's "apk" branch over HTTPS. It never runs while a run is being recorded.
 * Android always lets the installer decide; the first update asks you to allow "install unknown apps" for this app.
 */
object Updater {
    const val BASE = "https://raw.githubusercontent.com/jscott0708/local-connections/apk/"
    private val main = Handler(Looper.getMainLooper())

    fun installedCode(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    fun installedName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    /** Looks for a newer build and installs it. [say] gets short plain-English status lines on the main thread. */
    fun check(ctx: Context, say: (String) -> Unit) {
        if (RecordingService.isRecording) { say("Not while recording"); return }
        Thread {
            fun out(s: String) = main.post { say(s) }
            try {
                val c = open("version.json?t=" + System.currentTimeMillis())
                val info = c.inputStream.bufferedReader().readText().let { Json.parseObject(it) } ?: run { out("Update info unreadable"); return@Thread }
                val code = info.lng("versionCode") ?: run { out("Update info unreadable"); return@Thread }
                if (code <= installedCode(ctx)) { out("App is up to date (${installedName(ctx)})"); return@Thread }
                if (!ctx.packageManager.canRequestPackageInstalls()) {
                    main.post {
                        say("Allow \"Install unknown apps\" for IMS Run Logger, then press Update again")
                        ctx.startActivity(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return@Thread
                }
                out("Downloading update ${info.str("versionName") ?: code}…")
                val f = File(ctx.cacheDir, "update.apk")
                val d = open(info.str("apk") ?: "ims-run-logger-debug.apk", 60000)
                d.inputStream.use { i -> f.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
                val want = info.str("sha256")
                if (want != null && !want.equals(Hash.sha256(f), true)) { f.delete(); out("Download was damaged, try again"); return@Thread }
                install(ctx, f)
                out("Installing update…")
            } catch (e: Exception) { out("Could not check for updates (${e.javaClass.simpleName})") }
        }.start()
    }

    private fun open(path: String, readMs: Int = 10000): HttpURLConnection {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = readMs; c.useCaches = false
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        return c
    }

    private fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)   // silent when Android allows it
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("update", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o, 64 * 1024) }; s.fsync(o) }
            val intent = Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName)
            val pend = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            s.commit(pend.intentSender)
        }
    }
}
