package org.ims.runlogger

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.ims.runlogger.core.HrReading
import org.ims.runlogger.core.Parsers
import org.ims.runlogger.core.PowerReading
import org.ims.runlogger.core.RscReading
import java.util.UUID

fun u16(n: Int): UUID = UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", n))

interface SensorListener {
    fun onHr(r: HrReading) {}
    fun onRsc(r: RscReading) {}
    fun onPower(r: PowerReading) {}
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
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    @Volatile private var stopped = false
    private var attempt = 0
    private var failedInARow = 0
    private val ops = ArrayDeque<() -> Unit>()
    private var busy = false
    private val dis = HashMap<String, String>()
    private var batteryChr: BluetoothGattCharacteristic? = null
    private val batteryTick = object : Runnable { override fun run() { batteryChr?.let { enqueue { gatt?.readCharacteristic(it) } }; if (!stopped) main.postDelayed(this, 10 * 60_000L) } }

    fun start() { stopped = false; connect() }

    fun stop() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) { }
        gatt = null
    }

    private fun connect() {
        if (stopped) return
        l.onState(role, "searching…", false)
        try {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val dev = mgr.adapter.getRemoteDevice(mac)
            ops.clear(); busy = false
            gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) { l.onLog(role, "connect error: ${e.message}"); scheduleReconnect() }
    }

    private fun scheduleReconnect() {
        if (stopped) return
        try { gatt?.close() } catch (_: Exception) { }
        gatt = null
        val delay = if (attempt < BACKOFF_MS.size) BACKOFF_MS[attempt] else LATER_MS
        attempt++
        failedInARow++
        l.onLog(role, "reconnect in ${delay / 1000}s (attempt $attempt)")
        if (role == "stryd" && failedInARow >= 3) l.onState(role, "busy: is another device connected?", false)
        else l.onState(role, "searching…", false)
        main.postDelayed({ connect() }, delay)
    }

    // ---- GATT operation queue (Android allows one operation at a time)
    private fun enqueue(op: () -> Unit) { ops.addLast(op); if (!busy) next() }
    private fun next() {
        val op = ops.removeFirstOrNull()
        if (op == null) { busy = false; return }
        busy = true
        try { op() } catch (e: Exception) { l.onLog(role, "gatt op failed: ${e.message}"); next() }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (stopped) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    l.onLog(role, "connected"); l.onState(role, "connected", true)
                    main.postDelayed({ try { g.discoverServices() } catch (_: Exception) { } }, 300)
                } else {
                    l.onLog(role, "disconnected (status $status)"); l.onState(role, "searching…", false)
                    main.removeCallbacks(batteryTick)
                    scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (stopped) return@post
                attempt = 0; failedInARow = 0
                var wantHr = false
                for (svc in g.services) for (c in svc.characteristics) {
                    val isNotify = c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    if (svc.uuid == DIS_SVC && DIS_CHRS.containsKey(c.uuid) && c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) enqueue { g.readCharacteristic(c) }
                    if (svc.uuid == BAT_SVC && c.uuid == BAT_CHR) { batteryChr = c; enqueue { g.readCharacteristic(c) } }
                    if (isNotify) { enqueue { enableNotify(g, c) } }
                    if (c.uuid == HR_CHR) wantHr = true
                }
                l.onLog(role, "services ready (hr=$wantHr)")
                main.removeCallbacks(batteryTick); main.postDelayed(batteryTick, 10 * 60_000L)
            }
        }

        private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (!g.setCharacteristicNotification(c, true)) { l.onLog(role, "subscribe failed ${c.uuid}"); next(); return }
            val d = c.getDescriptor(CCCD)
            if (d == null) { l.onLog(role, "no CCCD ${c.uuid}"); next(); return }
            val indicate = c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
            val v = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION") run { d.value = v; if (!g.writeDescriptor(d)) { l.onLog(role, "subscribe write failed ${c.uuid}"); next() } }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) l.onLog(role, "subscribe status $status for ${d.characteristic.uuid}")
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
            when (id) {
                HR_CHR -> Parsers.heartRate(v)?.let { l.onHr(it) }
                RSC_CHR -> Parsers.rsc(v)?.let { l.onRsc(it) }
                CP_CHR -> Parsers.power(v)?.let { l.onPower(it) }
            }
        }
    }
}
