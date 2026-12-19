package org.ims.runlogger

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.Activity
import android.telephony.SmsManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends one text to several numbers and reports back when every "sent" receipt has arrived.
 * TODO-VERIFY on the Kompakt: whether a sideloaded app may send SMS at all, and whether Offline+ can allow SMS while data stays off.
 */
class SmsSender(private val ctx: Context) {
    private val counter = AtomicInteger(0)

    /** [onDone] gets true only if every recipient's "sent" receipt was OK. Always called exactly once, on the main thread. */
    fun send(text: String, recipients: List<String>, onDone: (ok: Boolean, detail: String) -> Unit) {
        if (recipients.isEmpty()) { onDone(false, "no recipients"); return }
        val sms = ctx.getSystemService(SmsManager::class.java)
        if (sms == null) { onDone(false, "no SMS service"); return }
        val id = counter.incrementAndGet()
        val sentAction = "org.ims.runlogger.SMS_SENT_$id"
        val delivAction = "org.ims.runlogger.SMS_DELIVERED_$id"
        var left = recipients.size; var allOk = true; var detail = "ok"
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var finished = false
        lateinit var sentReceiver: BroadcastReceiver
        lateinit var delivReceiver: BroadcastReceiver
        fun finish(ok: Boolean, d: String) {
            if (finished) return
            finished = true
            try { ctx.unregisterReceiver(sentReceiver) } catch (_: Exception) { }
            handler.postDelayed({ try { ctx.unregisterReceiver(delivReceiver) } catch (_: Exception) { } }, 10 * 60_000L)  // delivery reports can come late
            onDone(ok, d)
        }
        sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (resultCode != Activity.RESULT_OK) { allOk = false; detail = "send failed (code $resultCode)" }
                if (--left == 0) finish(allOk, detail)
            }
        }
        delivReceiver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { /* delivery receipt: logged by the service if wanted */ } }
        val flags = ContextCompatFlags.receiverNotExported()
        ctx.registerReceiver(sentReceiver, IntentFilter(sentAction), flags)
        ctx.registerReceiver(delivReceiver, IntentFilter(delivAction), flags)
        // Safety net: never wait forever for a receipt.
        handler.postDelayed({ finish(false, "no receipt") }, 90_000L)
        for ((n, to) in recipients.withIndex()) {
            val pi = PendingIntent.getBroadcast(ctx, id * 10 + n, Intent(sentAction).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val di = PendingIntent.getBroadcast(ctx, id * 10 + n, Intent(delivAction).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            try { sms.sendTextMessage(to, null, text, pi, di) } catch (e: Exception) { allOk = false; detail = e.message ?: "error"; if (--left == 0) finish(false, detail) }
        }
    }
}

object ContextCompatFlags {
    /** RECEIVER_NOT_EXPORTED = 4 (API 33+). On API 31-32 the flag-less call is used. */
    fun receiverNotExported(): Int = if (android.os.Build.VERSION.SDK_INT >= 33) 4 else 0
}
