package org.ims.runlogger

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.ims.runlogger.core.HrReading
import org.ims.runlogger.core.Parsers
import org.ims.runlogger.core.PowerReading
import org.ims.runlogger.core.RscReading
import java.util.UUID

fun u16(n: Int): UUID = UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", n))

interface SensorListener {
    fun onHr(role: String, r: HrReading) {}
    fun onRsc(role: String, r: RscReading) {}
    fun onPower(role: String, r: PowerReading) {}
    fun onRaw(role: String, chr: UUID, value: ByteArray)
    fun onBattery(role: String, pct: Int)
    fun onState(role: String, text: String, connected: Boolean)
    fun onDeviceInfo(role: String, manufacturer: String?, model: String?, firmware: String?, serial: String?)
    fun onLog(role: String, what: String)
}

/**
 * One BLE sensor (H10 or Stryd). Standard GATT only. Reconnects forever with backoff (2 s, 5 s, 10 s, then every 30 s).
 * Every other notifiable characteristic is subscribed to and handed on as raw bytes; failures there are logged, never fatal.
 */
@SuppressLint("MissingPermission")   // permissions are checked before a run starts
class BleSensor(private val ctx: Context, private val role: String, private val mac: String, private val l: SensorListener) {
    companion object {
        val HR_SVC = u16(0x180D); val HR_CHR = u16(0x2A37)
        val RSC_SVC = u16(0x1814); val RSC_CHR = u16(0x2A53)
        val CP_SVC = u16(0x1818); val CP_CHR = u16(0x2A63)
        val BAT_SVC = u16(0x180F); val BAT_CHR = u16(0x2A19)
        val DIS_SVC = u16(0x180A)
        val CCCD: UUID = u16(0x2902)
        val DIS_CHRS = mapOf(u16(0x2A29) to "mfr", u16(0x2A24) to "model", u16(0x2A26) to "fw", u16(0x2A25) to "serial", u16(0x2A28) to "sw")
        val BACKOFF_MS = longArrayOf(2000, 5000, 10000)
        const val LATER_MS = 30000L

        /** Android's Bluetooth stack is flaky when two devices connect and discover services at once, so setup is done one sensor at a time. */
        private val gateQueue = ArrayDeque<BleSensor>()
        private var gateHolder: BleSensor? = null
        private val gateHandler = Handler(Looper.getMainLooper())
        private fun gateAcquire(s: BleSensor) { if (gateHolder === s || gateQueue.contains(s)) return; gateQueue.addLast(s); gateNext() }
        private fun gateRelease(s: BleSensor) {
            gateQueue.remove(s)
            if (gateHolder === s) { gateHolder = null; gateHandler.removeCallbacksAndMessages(null); gateNext() }
        }
        private fun gateNext() {
            if (gateHolder != null) return
            val n = gateQueue.removeFirstOrNull() ?: return
            gateHolder = n
            gateHandler.postDelayed({ gateRelease(n) }, 15000)     // never hold the gate longer than 15 s
            n.doConnect()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    @Volatile private var stopped = false
    private var attempt = 0
    private var failedInARow = 0
    private val ops = ArrayDeque<() -> Unit>()
    private var busy = false
    private val dis = HashMap<String, String>()
    private var earlyDrops = 0
    private var safeMode = false          // after repeated early drops: only the standard data characteristics are used
    private var connectedAt = 0L
    private var extrasStarted = false
    private var setupDone = false
    private val opTimeout = Runnable { l.onLog(role, "gatt op timed out, moving on"); next() }
    private var batteryChr: BluetoothGattCharacteristic? = null
    private val batteryTick = object : Runnable { override fun run() { batteryChr?.let { enqueue { gatt?.readCharacteristic(it) } }; if (!stopped) main.postDelayed(this, 2 * 60_000L) } }

    fun start() { stopped = false; connect() }

    fun stop() {
        stopped = true
        gateRelease(this)
        main.removeCallbacksAndMessages(null)
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) { }
        gatt = null
    }

    private fun connect() { if (!stopped) { l.onState(role, "searching…", false); gateAcquire(this) } }

    private fun doConnect() {
        if (stopped) { gateRelease(this); return }
        try {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val dev = mgr.adapter.getRemoteDevice(mac)
            ops.clear(); busy = false
            extrasStarted = false; setupDone = false
            gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) { l.onLog(role, "connect error: ${e.message}"); gateRelease(this); scheduleReconnect() }
    }

    private fun scheduleReconnect() {
        if (stopped) return
        try { gatt?.close() } catch (_: Exception) { }
        gatt = null
        gateRelease(this)
        val delay = if (attempt < BACKOFF_MS.size) BACKOFF_MS[attempt] else LATER_MS
        attempt++
        failedInARow++
        l.onLog(role, "reconnect in ${delay / 1000}s (attempt $attempt)")
        if (role.startsWith("stryd") && failedInARow >= 3) l.onState(role, "busy: is another device connected?", false)
        else l.onState(role, "searching…", false)
        main.postDelayed({ connect() }, delay)
    }

    // ---- GATT operation queue (Android allows one operation at a time)
    private fun enqueue(op: () -> Unit) { ops.addLast(op); if (!busy) next() }
    private fun next() {
        main.removeCallbacks(opTimeout)
        val op = ops.removeFirstOrNull()
        if (op == null) {
            busy = false
            if (!setupDone) { setupDone = true; gateRelease(this) }   // standard data is subscribed: let the other sensor connect
            return
        }
        busy = true
        main.postDelayed(opTimeout, 4000)
        try { op() } catch (e: Exception) { l.onLog(role, "gatt op failed: ${e.message}"); next() }
    }

    /** Everything else that can notify is logged raw, but only after the data we care about is flowing. */
    private fun startExtras() {
        val g = gatt ?: return
        if (safeMode) { l.onLog(role, "safe mode: extra characteristics skipped"); return }
        extrasStarted = true
        main.postDelayed({
            for (svc in g.services) for (c in svc.characteristics) {
                val isNotify = c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (isNotify && c.uuid != HR_CHR && c.uuid != RSC_CHR && c.uuid != CP_CHR && c.uuid != u16(0x2A05)) enqueue { enableNotify(g, c) }
            }
        }, 1500)
    }

    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        if (!g.setCharacteristicNotification(c, true)) { l.onLog(role, "subscribe failed ${c.uuid}"); next(); return }
        val d = c.getDescriptor(CCCD)
        if (d == null) { l.onLog(role, "no CCCD ${c.uuid}"); next(); return }
        val indicate = c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
        val v = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION") run { d.value = v; if (!g.writeDescriptor(d)) { l.onLog(role, "subscribe write failed ${c.uuid}"); next() } }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (stopped) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connectedAt = SystemClock.elapsedRealtime()
                    l.onLog(role, "connected"); l.onState(role, "connected", true)
                    main.postDelayed({ try { g.discoverServices() } catch (_: Exception) { } }, 300)
                } else {
                    val up = SystemClock.elapsedRealtime() - connectedAt
                    l.onLog(role, "disconnected (status $status) after ${up} ms"); l.onState(role, "searching…", false)
                    if (extrasStarted && !safeMode && up < 8000 && ++earlyDrops >= 2) { safeMode = true; l.onLog(role, "safe mode on: extra characteristics will not be subscribed") }
                    main.removeCallbacks(opTimeout); ops.clear(); busy = false
                    main.removeCallbacks(batteryTick)
                    scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (stopped) return@post
                attempt = 0; failedInARow = 0
                // Full table of what the sensor offers, so nothing is guessed.
                val sb = StringBuilder("gatt status $status; ")
                for (svc in g.services) {
                    sb.append(svc.uuid.toString().substring(0, 8)).append('[')
                    for (c in svc.characteristics) sb.append(c.uuid.toString().substring(0, 8)).append(':').append(Integer.toHexString(c.properties)).append(' ')
                    sb.append("] ")
                }
                l.onLog(role, sb.toString())
                val prio = listOf(HR_CHR, RSC_CHR, CP_CHR)
                val all = g.services.flatMap { s -> s.characteristics.map { s to it } }
                fun notifies(c: BluetoothGattCharacteristic) = c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                // 1. the data we decode, first
                for (u in prio) all.firstOrNull { it.second.uuid == u && notifies(it.second) }?.let { (_, c) -> enqueue { enableNotify(g, c) } }
                // 2. battery and device info
                for ((svc, c) in all) {
                    if (svc.uuid == BAT_SVC && c.uuid == BAT_CHR) { batteryChr = c; enqueue { g.readCharacteristic(c) } }
                    if (svc.uuid == DIS_SVC && DIS_CHRS.containsKey(c.uuid) && c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) enqueue { g.readCharacteristic(c) }
                }
                if (ops.isEmpty() && !busy) next()
                main.removeCallbacks(batteryTick); main.postDelayed(batteryTick, 2 * 60_000L)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            l.onLog(role, "subscribe ${d.characteristic.uuid.toString().substring(0, 8)} status $status")
            main.post { next() }
        }

        @Deprecated("API < 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") handleRead(c, c.value, status)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) { handleRead(c, value, status) }

        private fun handleRead(c: BluetoothGattCharacteristic, v: ByteArray?, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && v != null) {
                if (c.uuid == BAT_CHR && v.isNotEmpty()) l.onBattery(role, v[0].toInt() and 0xFF)
                DIS_CHRS[c.uuid]?.let { key ->
                    dis[key] = String(v, Charsets.UTF_8).trim { it <= ' ' }
                    l.onDeviceInfo(role, dis["mfr"], dis["model"], dis["fw"], dis["serial"])
                }
            }
            main.post { next() }
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") handleNotify(c.uuid, c.value ?: return)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { handleNotify(c.uuid, value) }

        private fun handleNotify(id: UUID, v: ByteArray) {
            // Every packet goes to the raw log; the well-known ones are also decoded.
            l.onRaw(role, id, v)
            if (id == BAT_CHR && v.isNotEmpty()) l.onBattery(role, v[0].toInt() and 0xFF)   // the Stryd sends battery as a stream
            // Extra raw characteristics are only subscribed on the Stryd, and only after real speed/power data has arrived.
            // On the H10 they stop the heart-rate stream (seen in the logs), so the H10 never gets them.
            if (role.startsWith("stryd") && !extrasStarted && !safeMode && (id == RSC_CHR || id == CP_CHR)) main.post { if (!extrasStarted) startExtras() }
            when (id) {
                HR_CHR -> Parsers.heartRate(v)?.let { l.onHr(role, it) }
                RSC_CHR -> Parsers.rsc(v)?.let { l.onRsc(role, it) }
                CP_CHR -> Parsers.power(v)?.let { l.onPower(role, it) }
            }
        }
    }
}
