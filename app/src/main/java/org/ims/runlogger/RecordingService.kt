package org.ims.runlogger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.ims.runlogger.core.*
import java.io.File
import java.util.TimeZone
import java.util.UUID

/** What the screen shows. Immutable snapshot, replaced about once a second. */
data class Live(
    val recording: Boolean = false, val paused: Boolean = false, val timerMs: Long = 0, val distM: Double = 0.0,
    val hr: Int? = null, val speedMps: Double? = null, val power: Int? = null, val cadence: Int? = null,
    val h10: String = "not set up", val h10Connected: Boolean = false, val h10Battery: Int? = null, val strydBattery: Int? = null,
    val stryd2: String = "not set up", val stryd2Battery: Int? = null, val powerL: Int? = null, val powerR: Int? = null, val cadL: Int? = null, val cadR: Int? = null,
    val stryd: String = "not set up", val strydConnected: Boolean = false,
    val smsStatus: String = "", val message: String = "",
)

class RecordingService : Service(), SensorListener {
    companion object {
        const val ACTION_START = "org.ims.runlogger.START"
        const val ACTION_STOP = "org.ims.runlogger.STOP"
        const val ACTION_LAP = "org.ims.runlogger.LAP"
        private const val CHANNEL = "run"
        private const val NOTIF_ID = 1
        @Volatile var isRecording = false; private set
        @Volatile var live = Live(); private set
        @Volatile private var activeRawName: String? = null
        fun activeFiles(): Set<String> = activeRawName?.let { setOf(it, it.removeSuffix(".raw.jsonl") + ".fit") } ?: emptySet()
        fun activeRaw(): String? = activeRawName

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, RecordingService::class.java).setAction(ACTION_START))
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, RecordingService::class.java).setAction(ACTION_STOP)) }
        fun lap(ctx: Context) { ctx.startService(Intent(ctx, RecordingService::class.java).setAction(ACTION_LAP)) }
    }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var settings: Settings
    private var writer: JsonlWriter? = null
    private var rawName = ""
    private var wake: PowerManager.WakeLock? = null
    private var h10: BleSensor? = null
    private var stryd: BleSensor? = null
    private var stryd2: BleSensor? = null
    private var loc: LocationListener? = null

    // run state (guarded by lock)
    private val dist = DualDistance()
    private var startM = 0L
    private var pausedTotal = 0L; private var pausedSince = 0L; private var paused = false
    private var hr: Int? = null; private var hrAt = 0L
    private class Pod { var speed: Double? = null; var speedAt = 0L; var cad: Int? = null; var power: Int? = null; var powerAt = 0L }
    private val pods = hashMapOf("stryd" to Pod(), "stryd2" to Pod())     // "stryd" = left foot, "stryd2" = right foot
    private var speedAt = 0L
    private fun fresh(t: Long) = mono() - t <= 5000
    /** With two pods running, the live numbers are the average of the pods that are talking. */
    private val speed: Double? get() = pods.values.filter { it.speed != null && fresh(it.speedAt) }.map { it.speed!! }.let { if (it.isEmpty()) null else it.average() }
    private val cadence: Int? get() = pods.values.filter { it.cad != null && fresh(it.speedAt) }.map { it.cad!! }.let { if (it.isEmpty()) null else Math.round(it.average()).toInt() }
    private val power: Int? get() = pods.values.filter { it.power != null && fresh(it.powerAt) }.map { it.power!! }.let { if (it.isEmpty()) null else Math.round(it.average()).toInt() }
    private fun podPower(k: String): Int? = pods[k]!!.let { if (it.power != null && fresh(it.powerAt)) it.power else null }
    private fun podCad(k: String): Int? = pods[k]!!.let { if (it.cad != null && fresh(it.speedAt)) it.cad else null }
    private var stillSince = 0L
    private var gpsDist = 0.0; private var lastLoc: Location? = null; private var gpsOffset = 0.0; private var splitDist = 0.0
    private var lat: Double? = null; private var lon: Double? = null
    private var h10Batt: Int? = null; private var strydBatt: Int? = null; private var stryd2Batt: Int? = null
    private var h10State = "not set up"; private var h10Up = false; private var strydState = "not set up"; private var strydUp = false; private var stryd2State = "not set up"; private var stryd2Up = false
    private var tick = 0
    private var splitter: SplitDetector? = null
    private val smsQueue = SmsQueue(); private var smsBusy = false; private var smsStatus = ""
    private lateinit var smsSender: SmsSender
    private val unit get() = settings.units

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        settings = Settings(this)
        when (intent?.action) {
            ACTION_START -> if (!isRecording) startRun()
            ACTION_STOP -> stopRun()
            ACTION_LAP -> if (isRecording) synchronized(lock) { log { t, m -> LogLines.lap(t, m) } }
        }
        return START_NOT_STICKY   // if Android kills us, the run is rebuilt from the .jsonl next time the app opens
    }

    // ------------------------------------------------------------------ start / stop
    @SuppressLint("MissingPermission", "WakelockTimeout")
    private fun startRun() {
        smsSender = SmsSender(this)
        val nowT = System.currentTimeMillis()
        val gpsOn = settings.gps && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording a run", NotificationManager.IMPORTANCE_LOW))
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (gpsOn) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        startForeground(NOTIF_ID, notification("Recording run — 0:00:00"), type)

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "imsrunlogger:run").also { it.acquire() }

        val stamp = Storage.stamp(nowT)
        rawName = "$stamp.raw.jsonl"
        activeRawName = rawName
        writer = JsonlWriter(Storage.rawFile(this, stamp))
        startM = SystemClock.elapsedRealtimeNanos() / 1_000_000
        synchronized(lock) {
            log { t, m -> LogLines.event(t, m, "start") }
            log { t, m -> LogLines.event(t, m, "device", "role" to "phone", "name" to "IMS Kompakt", "model" to Build.MODEL, "fw" to Build.VERSION.RELEASE, "mfr" to 255) }
            val len = settings.splitLength
            splitter = if (!settings.smsOn) null else if (settings.splitByDistance) SplitDetector(len * unit.metersPer, null) else SplitDetector(null, settings.splitMinutes * 60_000L)
        }
        isRecording = true
        publish("")

        settings.h10Mac?.let { h10 = BleSensor(this, "h10", it, this).also { s -> h10State = "searching…"; s.start() } }
        settings.strydMac?.let { stryd = BleSensor(this, "stryd", it, this).also { s -> strydState = "searching…"; s.start() } }
        settings.stryd2Mac?.let { stryd2 = BleSensor(this, "stryd2", it, this).also { s -> stryd2State = "searching…"; s.start() } }
        if (gpsOn) startGps()
        main.postDelayed(ticker, 1000)
    }

    private fun stopRun() {
        if (!isRecording) { stopSelf(); return }
        isRecording = false
        main.removeCallbacks(ticker)
        h10?.stop(); stryd?.stop(); stryd2?.stop(); h10 = null; stryd = null; stryd2 = null
        stopGps()
        val name = rawName
        synchronized(lock) { log { t, m -> LogLines.event(t, m, "stop") } }
        writer?.close(); writer = null
        publish("Saving run…")
        Thread {
            var msg: String
            try {
                val raw = File(Storage.runsDir(this), name)
                val fit = File(Storage.runsDir(this), name.removeSuffix(".raw.jsonl") + ".fit")
                val tmp = File(fit.parentFile, fit.name + ".part")
                val tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
                val r = FitBuilder.build(raw, tmp, tz)
                tmp.renameTo(fit)
                Storage.saveIndex(this, fit.name, r)
                msg = "Run saved"
            } catch (e: Exception) { msg = "Run saved as raw log only (FIT failed: ${e.message}); it will be rebuilt at next start" }
            activeRawName = null
            live = Live(message = msg, smsStatus = smsStatus)
            if (!settings.raceMode) SyncWorker.syncNow(applicationContext)
            main.post { releaseWake(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }.start()
    }

    private fun releaseWake() { try { wake?.takeIf { it.isHeld }?.release() } catch (_: Exception) { }; wake = null }
    override fun onDestroy() { try { writer?.close() } catch (_: Exception) { }; releaseWake(); super.onDestroy() }

    // ------------------------------------------------------------------ the 1-second tick
    private val ticker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            try { tickOnce() } catch (e: Exception) { /* never let a bug stop the recording */ }
            main.postDelayed(this, 1000)
        }
    }

    private fun mono() = SystemClock.elapsedRealtimeNanos() / 1_000_000

    private fun tickOnce() {
        val m = mono()
        synchronized(lock) {
            tick++
            if (hr != null && m - hrAt > 5000) hr = null
            val timer = timerMs(m)
            if (settings.autoPause) {
                val still = (speed ?: 0.0) < 0.3
                if (!paused) { if (still) { if (stillSince == 0L) stillSince = m else if (m - stillSince >= 10_000) { paused = true; pausedSince = m; log { t, mm -> LogLines.event(t, mm, "pause") } } } else stillSince = 0 }
                else if (!still) { paused = false; pausedTotal += m - pausedSince; stillSince = 0; log { t, mm -> LogLines.event(t, mm, "resume") } }
            }
            val d = currentDistance()
            if (!paused) {
                splitter?.onSample(SplitSample(timer, d, hr, power, cadence))?.forEach { onSplit(it) }
            }
            if (tick % 10 == 0) writer?.flush()                 // safety copy: at most 10 s can be lost
            if (tick % 30 == 0) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Recording run — " + Fmt.clock(timer / 1000, true)))
            if (smsQueue.retryDue(System.currentTimeMillis()) && !smsBusy) attemptSms()
            publish("")
        }
    }

    private fun timerMs(m: Long): Long = (m - startM) - pausedTotal - (if (paused) m - pausedSince else 0L)

    /** Stryd distance; if Stryd is missing for 30 s and GPS is on, GPS distance carries on from the same point. Never goes backwards. */
    private fun currentDistance(): Double {
        val m = mono()
        val strydFresh = m - speedAt < 30_000 && speedAt != 0L
        val cand = if (strydFresh || lastLoc == null) dist.meters else gpsDist + gpsOffset
        if (strydFresh) gpsOffset = dist.meters - gpsDist
        if (cand > splitDist) splitDist = cand
        return splitDist
    }

    private fun publish(message: String) {
        val m = mono()
        live = synchronized(lock) {
            Live(recording = isRecording, paused = paused, timerMs = if (isRecording) timerMs(m) else 0, distM = splitDist.coerceAtLeast(dist.meters),
                hr = hr, speedMps = speed, power = power, cadence = cadence,
                h10 = h10State, h10Connected = h10Up, h10Battery = h10Batt, strydBattery = strydBatt, stryd = strydState, strydConnected = strydUp,
                stryd2 = stryd2State, stryd2Battery = stryd2Batt, powerL = podPower("stryd"), powerR = podPower("stryd2"), cadL = podCad("stryd"), cadR = podCad("stryd2"),
                smsStatus = smsStatus, message = message)
        }
    }

    // ------------------------------------------------------------------ logging
    private inline fun log(build: (Long, Long) -> String) {
        val w = writer ?: return
        w.write(build(System.currentTimeMillis(), mono()))
    }

    // ------------------------------------------------------------------ sensor callbacks (any thread)
    override fun onHr(role: String, r: HrReading) = synchronized(lock) {
        if (r.bpm in 1..254) { hr = r.bpm; hrAt = mono() }
        log { t, m -> LogLines.hr(t, m, r.bpm, r.rrMs) }
    }
    override fun onRsc(role: String, r: RscReading) = synchronized(lock) {
        val pd = pods[role] ?: pods["stryd"]!!
        pd.speed = r.speedMps; pd.speedAt = mono(); pd.cad = r.cadenceSpm; speedAt = pd.speedAt
        dist.onRsc(role, System.currentTimeMillis(), r.speedMps, r.totalDistanceM)
        log { t, m -> LogLines.rsc(t, m, r, role) }
    }
    override fun onPower(role: String, r: PowerReading) {
        synchronized(lock) { if (r.watts >= 0) { val pd = pods[role] ?: pods["stryd"]!!; pd.power = r.watts; pd.powerAt = mono() } }
    }
    override fun onRaw(role: String, chr: UUID, value: ByteArray) {
        synchronized(lock) { log { t, m -> LogLines.raw(t, m, role, chr.toString(), value) } }
    }
    override fun onBattery(role: String, pct: Int) = synchronized(lock) {
        val changed = when (role) { "h10" -> h10Batt != pct; "stryd2" -> stryd2Batt != pct; else -> strydBatt != pct }
        when (role) { "h10" -> { h10Batt = pct; settings.h10Battery = pct }; "stryd2" -> { stryd2Batt = pct; settings.stryd2Battery = pct }; else -> { strydBatt = pct; settings.strydBattery = pct } }
        settings.batteryTime = System.currentTimeMillis()
        if (changed) log { t, m -> LogLines.battery(t, m, role, pct) }
    }
    override fun onState(role: String, text: String, connected: Boolean) = synchronized(lock) {
        when (role) { "h10" -> { h10State = text; h10Up = connected }; "stryd2" -> { stryd2State = text; stryd2Up = connected }; else -> { strydState = text; strydUp = connected } }
        log { t, m -> LogLines.event(t, m, "sensor", "role" to role, "text" to text, "up" to connected) }
    }
    override fun onDeviceInfo(role: String, manufacturer: String?, model: String?, firmware: String?, serial: String?) = synchronized(lock) {
        log { t, m -> LogLines.event(t, m, "device", "role" to role, "name" to (model ?: manufacturer), "model" to model, "fw" to firmware, "serial" to serial, "mfrName" to manufacturer, "mfr" to (if (role == "h10") 123 else null)) }
    }
    override fun onLog(role: String, what: String) = synchronized(lock) { log { t, m -> LogLines.event(t, m, "log", "role" to role, "what" to what) } }

    // ------------------------------------------------------------------ GPS (plain LocationManager, no Google services)
    @SuppressLint("MissingPermission")
    private fun startGps() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val l = LocationListener { loc ->
            synchronized(lock) {
                lastLoc?.let { gpsDist += it.distanceTo(loc) }
                lastLoc = loc; lat = loc.latitude; lon = loc.longitude
                log { t, m -> LogLines.gps(t, m, loc.latitude, loc.longitude, if (loc.hasAltitude()) loc.altitude else null) }
            }
        }
        this.loc = l
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, l, Looper.getMainLooper()) } catch (e: Exception) { onLog("phone", "gps failed: ${e.message}") }
    }
    private fun stopGps() { try { loc?.let { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) } } catch (_: Exception) { }; loc = null }

    // ------------------------------------------------------------------ split texts
    private fun phoneBattery(): Int? = try { (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } } catch (_: Exception) { null }

    private fun onSplit(s: Split) {
        val ctx = SmsContext(unit, settings.splitByDistance, phoneBattery(), h10Batt, strydBatt, lat, lon, loc != null)
        val built = SmsMessage.build(s, settings.smsFields, ctx)
        val label = if (settings.splitByDistance) unit.label.replaceFirstChar { it.uppercase() } else "#"
        smsQueue.enqueue(SmsQueue.Pending(s.number, built.text, label, s.splitMs / 1000))
        smsStatus = "Text ${label.lowercase()} ${s.number} waiting"
        if (!smsBusy) attemptSms()
    }

    /** Sends the newest split first, then one catch-up text for older ones. Failures retry every 2 minutes. */
    private fun attemptSms() {
        val plan = smsQueue.plan()
        if (plan.isEmpty()) return
        smsBusy = true
        sendStep(plan, 0)
    }

    private fun sendStep(plan: List<SmsQueue.Out>, i: Int) {
        if (i >= plan.size) { smsBusy = false; return }
        val out = plan[i]
        smsSender.send(out.text, settings.smsRecipients) { ok, detail ->
            synchronized(lock) {
                log { t, m -> LogLines.event(t, m, "sms", "text" to out.text, "to" to settings.smsRecipients.size, "ok" to ok, "detail" to detail) }
                if (ok) {
                    smsQueue.ack(out.covers)
                    smsStatus = "Text ${out.covers.last()} sent \u2713"
                    sendStep(plan, i + 1)
                } else {
                    smsQueue.failed(System.currentTimeMillis())
                    smsStatus = "Text ${out.covers.last()} failed, retrying"
                    smsBusy = false
                }
            }
        }
    }

    // ------------------------------------------------------------------ notification
    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setContentTitle(text).setSmallIcon(android.R.drawable.presence_online)
            .setOngoing(true).setContentIntent(pi).build()
    }
}
