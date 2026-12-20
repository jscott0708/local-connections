package org.ims.runlogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.ims.runlogger.core.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One activity, four plain screens built in code: black on white, big text, no animation, slow refresh (E-ink).
 * TODO-VERIFY: all of this on the real Kompakt screen.
 */
class MainActivity : Activity() {
    private enum class Screen { HOME, RUNNING, RUNS, RUN, SETTINGS, SCAN_H10, SCAN_STRYD, SCAN_STRYD2, HELP }

    private lateinit var settings: Settings
    private lateinit var root: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private var screen = Screen.HOME
    private var pendingAfterPermission: (() -> Unit)? = null
    private val refresher = object : Runnable {
        override fun run() {
            if (screen == Screen.HOME || screen == Screen.RUNNING) {
                if (screen == Screen.HOME && RecordingService.live.recording) show(Screen.RUNNING)
                else if (screen == Screen.RUNNING && !RecordingService.live.recording) show(Screen.HOME)
                else render()
            }
            ui.postDelayed(this, 3000)       // E-ink: redraw every 3 s at most
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        settings = Settings(this)
        window.setWindowAnimations(0)
        val sv = ScrollView(this).apply { setBackgroundColor(Color.WHITE); isFillViewport = true }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(14)) }
        sv.addView(root)
        setContentView(sv)
        SyncWorker.schedulePeriodic(this)
        Thread {
            Storage.recoverUnfinished(this, settings, RecordingService.activeRaw())
            if (!settings.raceMode) SyncWorker.syncNow(applicationContext)
            ui.post { if (screen == Screen.HOME) render() }
        }.start()
        screen = if (RecordingService.isRecording) Screen.RUNNING else Screen.HOME
        render()
        if (settings.autoUpdate && !RecordingService.isRecording && SyncWorker.onWifi(this)) Updater.check(this) { updateMsg = it; if (screen == Screen.HOME) render() }
    }

    override fun onResume() { super.onResume(); ui.postDelayed(refresher, 3000) }
    override fun onPause() { ui.removeCallbacks(refresher); stopScan(); super.onPause() }

    private fun show(s: Screen) { screen = s; render() }
    private fun render() {
        root.removeAllViews()
        when (screen) {
            Screen.HOME -> home(); Screen.RUNNING -> running(); Screen.RUNS -> runs(); Screen.RUN -> runDetail(); Screen.SETTINGS -> settingsScreen()
            Screen.SCAN_H10 -> scan("h10"); Screen.SCAN_STRYD -> scan("stryd"); Screen.SCAN_STRYD2 -> scan("stryd2"); Screen.HELP -> help()
        }
    }

    // ------------------------------------------------------------------ small view helpers (all black on white)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun text(s: String, sp: Float = 20f, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = s; textSize = sp; setTextColor(Color.BLACK); if (bold) setTypeface(null, Typeface.BOLD); setPadding(0, dp(4), 0, dp(4))
    }.also { root.addView(it) }
    private fun button(label: String, sp: Float = 22f, heightDp: Int = 64, onClick: () -> Unit): Button = Button(this).apply {
        text = label; textSize = sp; isAllCaps = false; setTextColor(Color.BLACK)
        background = GradientDrawable().apply { setColor(Color.WHITE); setStroke(dp(3), Color.BLACK); cornerRadius = 0f }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)).apply { topMargin = dp(8) }
    }.also { root.addView(it) }
    private fun field(label: String, value: String, pwd: Boolean = false, number: Boolean = false): EditText {
        text(label, 16f)
        return EditText(this).apply {
            setText(value); textSize = 20f; setTextColor(Color.BLACK); setSingleLine()
            inputType = if (pwd) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else if (number) InputType.TYPE_CLASS_TEXT else InputType.TYPE_CLASS_TEXT
        }.also { root.addView(it) }
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ HOME
    private fun home() {
        val live = RecordingService.live
        text("IMS Run Logger", 26f, true)
        button("Start run", 40f, 150) { requestThen(neededForRun()) { startRun() } }
        fun b(v: Int?) = if (v == null) "--" else "$v%" + (if (v <= 20) " LOW" else "")
        text("BATTERIES", 16f, true)
        text("Heart strap  " + b(live.h10Battery ?: settings.h10Battery.takeIf { it >= 0 }), 28f, true)
        text((if (settings.stryd2Mac != null) "Stryd left  " else "Stryd  ") + b(live.strydBattery ?: settings.strydBattery.takeIf { it >= 0 }), 28f, true)
        if (settings.stryd2Mac != null) text("Stryd right  " + b(live.stryd2Battery ?: settings.stryd2Battery.takeIf { it >= 0 }), 28f, true)
        text("Heart: " + sensorLine(settings.h10Mac, live.h10, live.h10Battery ?: settings.h10Battery.takeIf { it >= 0 }), 20f)
        text((if (settings.stryd2Mac != null) "Stryd L: " else "Stryd: ") + sensorLine(settings.strydMac, live.stryd, live.strydBattery ?: settings.strydBattery.takeIf { it >= 0 }), 20f)
        if (settings.stryd2Mac != null) text("Stryd R: " + sensorLine(settings.stryd2Mac, live.stryd2, live.stryd2Battery ?: settings.stryd2Battery.takeIf { it >= 0 }), 20f)
        if (settings.batteryTime > 0) text("Battery as of " + SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(settings.batteryTime)) + " (updates when a run starts)", 13f)
        val unsynced = unsyncedCount()
        text("Runs waiting to sync: $unsynced", 18f)
        text("Last sync: " + (if (settings.lastSync > 0) SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(settings.lastSync)) else "never") + (settings.lastSyncMessage.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""), 16f)
        settings.lastRecovered?.let { text(it, 18f, true) }
        if (live.message.isNotEmpty()) text(live.message, 18f)
        if (settings.raceMode) text("Race mode: syncing is off. Cellular on for texts; Wi-Fi and mobile data off (set in the phone's own settings).", 16f)
        button("Past runs") { show(Screen.RUNS) }
        button("Settings") { show(Screen.SETTINGS) }
        button("Sync now") { if (SyncWorker.onWifi(this)) { SyncWorker.syncNow(this); toast("Syncing in the background") } else toast("Not on Wi-Fi") }
        button("Help") { show(Screen.HELP) }
        text("Version " + Updater.installedName(this) + (updateMsg?.let { "  -  $it" } ?: ""), 14f)
        button("Update app", 18f, 52) { Updater.check(this) { updateMsg = it; if (screen == Screen.HOME) render() } }
    }
    private var updateMsg: String? = null

    private fun sensorLine(mac: String?, state: String, batt: Int?): String =
        if (mac == null) "not set up (Settings)" else state.let { if (it == "not set up") "ready" else it } + (batt?.let { "   battery $it%" + (if (it <= 20) "  LOW" else "") } ?: "")

    private fun unsyncedCount(): Int {
        val dir = Storage.runsDir(this); val st = SyncState(File(dir, "sync-state.json"))
        return (dir.listFiles() ?: emptyArray()).count { it.name.endsWith(".fit") && !st.isConfirmed(it) }
    }

    // ------------------------------------------------------------------ RUNNING
    private fun running() {
        val l = RecordingService.live
        text(if (l.paused) "PAUSED" else "Recording", 18f, true)
        fun big(label: String, value: String) { text(label, 16f); text(value, 52f, true) }
        big("TIME", Fmt.clock(l.timerMs / 1000, true))
        big("HEART RATE", l.hr?.toString() ?: "--")
        big("PACE /" + settings.units.label, Fmt.pace(l.speedMps, settings.units))
        big("POWER W", l.power?.toString() ?: "--")
        text("Distance ${Fmt.distance(l.distM, settings.units)} ${settings.units.label}    Cadence ${l.cadence ?: "--"}", 22f)
        text("Heart: ${l.h10}  ${battText(l.h10Battery)}", 18f)
        text((if (settings.stryd2Mac != null) "Stryd L: " else "Stryd: ") + "${l.stryd}  ${battText(l.strydBattery)}", 18f)
        if (settings.stryd2Mac != null) {
            text("Stryd R: ${l.stryd2}  ${battText(l.stryd2Battery)}", 18f)
            val a = l.powerL; val b = l.powerR
            text("Power  L ${a ?: "--"}   R ${b ?: "--"}" + (if (a != null && b != null && a + b > 0) "   balance L ${100 - Math.round(b * 100.0 / (a + b))}% / R ${Math.round(b * 100.0 / (a + b))}%" else ""), 20f)
            text("Cadence  L ${l.cadL ?: "--"}   R ${l.cadR ?: "--"}", 20f)
        }
        if (l.smsStatus.isNotEmpty()) text(l.smsStatus, 18f)
        button("Lap", 24f, 64) { RecordingService.lap(this) }
        // Stop needs a long press so it can't happen by accident.
        val stop = button("Hold to STOP", 24f, 72) { toast("Keep holding to stop") }
        stop.setOnLongClickListener { RecordingService.stop(this); true }
    }

    private fun battText(p: Int?): String = if (p == null) "battery --" else "battery $p%" + (if (p <= 20) "  LOW" else "")

    private fun neededForRun(): List<String> {
        val p = ArrayList<String>()
        p.add(Manifest.permission.BLUETOOTH_CONNECT); p.add(Manifest.permission.BLUETOOTH_SCAN)
        if (android.os.Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
        if (settings.gps) p.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (settings.smsOn) p.add(Manifest.permission.SEND_SMS)
        return p
    }

    private fun startRun() {
        askBatteryOptimizationOnce {
            RecordingService.start(this)
            ui.postDelayed({ show(Screen.RUNNING) }, 600)
        }
    }

    private fun askBatteryOptimizationOnce(then: () -> Unit) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (settings.helpShown || pm.isIgnoringBatteryOptimizations(packageName)) { then(); return }
        settings.helpShown = true
        AlertDialog.Builder(this).setTitle("Keep recording with the screen off")
            .setMessage("Android may stop apps that run for a long time. Please choose \"Allow\" on the next screen so your run is never cut short.")
            .setPositiveButton("OK") { _, _ ->
                try { startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
                then()
            }.setCancelable(false).show()
    }

    // ------------------------------------------------------------------ permissions
    private fun requestThen(perms: List<String>, action: () -> Unit) {
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { action(); return }
        pendingAfterPermission = action
        requestPermissions(missing.toTypedArray(), 42)
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val a = pendingAfterPermission; pendingAfterPermission = null
        val denied = perms.indices.filter { results[it] != PackageManager.PERMISSION_GRANTED }.map { perms[it].substringAfterLast('.') }
        // Bluetooth is essential; the rest only switches that feature off.
        if (denied.any { it.startsWith("BLUETOOTH") }) { toast("Bluetooth permission is needed to read the sensors"); return }
        if (denied.isNotEmpty()) toast("Not allowed: " + denied.joinToString(", ") + ". That feature will not work.")
        a?.invoke()
    }

    // ------------------------------------------------------------------ RUNS
    private fun runs() {
        text("Past runs", 26f, true)
        val dir = Storage.runsDir(this); val st = SyncState(File(dir, "sync-state.json"))
        val list = Storage.listRuns(this)
        if (list.isEmpty()) text("No runs yet.", 20f)
        for (r in list) {
            val synced = st.get(r.name)?.let { File(dir, r.name).length() == it.size } == true
            button(SimpleDateFormat("EEE MMM d, HH:mm", Locale.US).format(Date(r.startMs)) + "\n" +
                Fmt.clock(r.durationS, true) + "   " + Fmt.distance(r.distM, settings.units) + " " + settings.units.label +
                "   HR " + (r.avgHr ?: "--") + "   " + (if (synced) "synced \u2713" else "waiting"), 17f, 92) { openRun(r) }
        }
        button("Back") { show(Screen.HOME) }
    }

    // ------------------------------------------------------------------ RUN VIEWER
    private var runInfo: Storage.RunInfo? = null
    private var series: RunSeries? = null
    private var seriesMsg = ""
    private var runTab = 0                       // 0 graphs, 1 splits, 2 averages
    private var splitUnits: Units = Units.MILES
    private var chartCursor = 0
    private var readout: TextView? = null
    private var chart: RunChartView? = null

    private fun openRun(r: Storage.RunInfo) {
        runInfo = r; confirmDelete = false; series = null; seriesMsg = "Loading…"; runTab = 0; chartCursor = 0; splitUnits = settings.units
        show(Screen.RUN)
        val raw = Storage.rawFile(this, Storage.baseName(File(r.name)))
        Thread {
            var msg = ""; var res: RunSeries? = null
            if (!raw.exists()) msg = "The detailed log for this run is no longer on the phone (it is removed after it has synced and the keep-days setting has passed), so it cannot be graphed. The .fit file is still on the server."
            else try { res = RunSeries.build(raw); if (res.n < 2) { msg = "This run is too short to graph."; res = null } } catch (e: Exception) { msg = "Could not read this run's log: ${e.message}" }
            ui.post { if (runInfo === r) { series = res; seriesMsg = msg; if (screen == Screen.RUN) render() } }
        }.start()
    }

    private fun readoutText(s: RunSeries, i: Int, u: Units): String {
        fun v(x: Int) = if (x < 0) "--" else x.toString()
        val pace = chart?.paceSmooth?.get(i)?.let { Fmt.pace(it, u) } ?: "--"
        val sb = StringBuilder()
        sb.append("Time ${Fmt.clock(i.toLong())}    Distance ${Fmt.distance(s.dist[i], u)} ${u.label}\n")
        sb.append("Heart ${v(s.hr[i])}    Pace $pace /${u.label}\n")
        sb.append("Cadence ${v(s.cad[i])}" + (if (s.twoPods) "   (L ${v(s.cadL[i])}  R ${v(s.cadR[i])})" else "") + "\n")
        sb.append("Power ${v(s.pw[i])} W" + (if (s.twoPods) "   (L ${v(s.pwL[i])}  R ${v(s.pwR[i])})" else ""))
        if (s.twoPods && s.pwL[i] >= 0 && s.pwR[i] >= 0 && s.pwL[i] + s.pwR[i] > 0) {
            val r = Math.round(s.pwR[i] * 100.0 / (s.pwL[i] + s.pwR[i])).toInt(); sb.append("\nBalance  L ${100 - r}% / R $r%")
        }
        return sb.toString()
    }

    private fun formReadout(s: RunSeries, i: Int, u: Units): String {
        fun f(m: RunSeries.Metric, x: Double) = if (x.isNaN()) "--" else if (m.decimals == 0) Math.round(x).toString() else String.format(Locale.US, "%.${m.decimals}f", x)
        val sb = StringBuilder("Time ${Fmt.clock(i.toLong())}    Distance ${Fmt.distance(s.dist[i], u)} ${u.label}")
        for (k in listOf("gct", "vo", "fp", "lss", "ilr", "vr")) {
            val m = s.metric(k) ?: continue
            sb.append("\n${m.name} ${f(m, m.avg[i])} ${m.unit}" + (if (s.twoPods) "   (L ${f(m, m.l[i])}  R ${f(m, m.r[i])})" else ""))
        }
        if (s.twoPods) { val a = s.metric("gct")!!; if (!a.l[i].isNaN() && !a.r[i].isNaN()) { val l = Math.round(a.l[i] * 100 / (a.l[i] + a.r[i])).toInt(); sb.append("\nGround contact balance  L $l% / R ${100 - l}%") } }
        val sp = s.speed[i]; val c = s.cad[i]
        if (!sp.isNaN() && c > 0 && sp > 0.3) sb.append("\nStep length " + String.format(Locale.US, "%.2f", sp / (c / 60.0)) + " m")
        return sb.toString()
    }

    private var confirmDelete = false

    /** Delete button for the open run: two taps, and a plain warning if the server does not have it yet. */
    private fun deleteSection(r: Storage.RunInfo) {
        val dir = Storage.runsDir(this)
        if (!confirmDelete) { button("Delete this run", 18f, 56) { if (RecordingService.live.recording) toast("Stop recording first") else { confirmDelete = true; render() } }; return }
        val synced = SyncState(File(dir, "sync-state.json")).let { st -> File(dir, r.name).let { f -> f.exists() && st.isConfirmed(f) } }
        text(if (synced) "Delete this run from the phone? The copy on the server stays."
             else "This run has NOT reached the server yet. Deleting it here loses it for good. Delete anyway?", 18f, true)
        button("Yes, delete it", 20f, 64) {
            val res = try { RunDelete.delete(dir, r.name) } catch (e: Exception) { toast("Could not delete: ${e.message}"); null }
            confirmDelete = false
            if (res != null) { toast("Run deleted"); runInfo = null; series = null; show(Screen.RUNS) } else render()
        }
        button("No, keep it", 20f, 64) { confirmDelete = false; render() }
    }

    private fun runDetail() {
        val r = runInfo ?: run { show(Screen.RUNS); return }
        text(SimpleDateFormat("EEE MMM d, HH:mm", Locale.US).format(Date(r.startMs)), 22f, true)
        val s = series
        if (s == null) { text(seriesMsg, 18f); deleteSection(r); button("Back") { confirmDelete = false; show(Screen.RUNS) }; return }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tab(label: String, n: Int) {
            val b = Button(this).apply {
                text = label; textSize = 15f; isAllCaps = false
                setTextColor(if (runTab == n) Color.WHITE else Color.BLACK)
                background = GradientDrawable().apply { setColor(if (runTab == n) Color.BLACK else Color.WHITE); setStroke(dp(3), Color.BLACK); cornerRadius = 0f }
                setOnClickListener { runTab = n; render() }
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
            }
            row.addView(b)
        }
        tab("Graphs", 0); tab("Form", 3); tab("Splits", 1); tab("Averages", 2)
        root.addView(row)
        when (runTab) { 0 -> runGraphs(s, 0); 3 -> runGraphs(s, 1); 1 -> runSplits(s); else -> runAverages(s) }
        deleteSection(r)
        button("Back") { confirmDelete = false; show(Screen.RUNS) }
    }

    private fun runGraphs(s: RunSeries, page: Int) {
        val u = settings.units
        val ro = text("", 18f); readout = ro
        val read: (Int) -> String = { i -> if (page == 1) formReadout(s, i, u) else readoutText(s, i, u) }
        val cv = RunChartView(this, s, u, page) { i -> chartCursor = i; ro.text = read(i) }
        chart = cv
        chartCursor = chartCursor.coerceIn(0, s.n - 1); cv.cursor = chartCursor; ro.text = read(chartCursor)
        root.addView(cv)
        val steps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun step(label: String, d: Int) {
            steps.addView(Button(this).apply {
                text = label; textSize = 16f; isAllCaps = false; setTextColor(Color.BLACK)
                background = GradientDrawable().apply { setColor(Color.WHITE); setStroke(dp(2), Color.BLACK); cornerRadius = 0f }
                setOnClickListener { chartCursor = (chartCursor + d).coerceIn(0, s.n - 1); cv.cursor = chartCursor; ro.text = read(chartCursor) }
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
            })
        }
        step("-30s", -30); step("-1s", -1); step("+1s", 1); step("+30s", 30)
        root.addView(steps)
        text("Touch and drag on the graphs, or use the buttons, to read any moment. Pace is a 5-second average.", 14f)
    }

    private fun runSplits(s: RunSeries) {
        val u = splitUnits
        button(if (u == Units.MILES) "Showing miles  (tap for km)" else "Showing km  (tap for miles)", 18f, 52) { splitUnits = if (u == Units.MILES) Units.KM else Units.MILES; render() }
        val rows = s.splits(u.metersPer)
        if (rows.isEmpty()) { text("Not enough distance for a split yet.", 18f); return }
        val tv = text("", 15f); tv.typeface = Typeface.MONOSPACE
        val sb = StringBuilder(String.format(Locale.US, "%-3s%6s%7s%4s%4s%4s%4s\n", "#", "Time", "Pace", "HR", "Pwr", "Cad", "GCT"))
        fun x(v: Int?) = v?.toString() ?: "--"
        var partial: SplitNote? = null
        for (r in rows) {
            val pace = Fmt.pace(r.distM / r.timeS, u)
            sb.append(String.format(Locale.US, "%-3s%6s%7s%4s%4s%4s%4s\n", if (r.partial) "${r.number}*" else "${r.number}", Fmt.clock(Math.round(r.timeS)), pace, x(r.hr), x(r.power), x(r.cadence), x(r.gct)))
            if (r.partial) partial = SplitNote(r.distM)
        }
        tv.text = sb.toString()
        text("Pace is per ${u.label}. " + (partial?.let { "* last split is only ${Fmt.distance(it.distM, u)} ${u.label}; its pace is for that distance." } ?: ""), 14f)
    }
    private class SplitNote(val distM: Double)

    private fun runAverages(s: RunSeries) {
        val m = s.summary(); val u = settings.units
        fun v(x: Int?, unit: String = "") = x?.let { "$it$unit" } ?: "--"
        val sb = StringBuilder()
        sb.append("Time        ${Fmt.clock(m.durationS.toLong(), true)}\n")
        sb.append("Distance    ${Fmt.distance(m.distM, u)} ${u.label}\n")
        sb.append("Avg pace    ${Fmt.pace(m.avgSpeed, u)} /${u.label}\n")
        sb.append("Best pace   ${Fmt.pace(m.maxSpeed, u)} /${u.label}  (5 s)\n\n")
        sb.append("Heart rate  avg ${v(m.avgHr)}   max ${v(m.maxHr)}   min ${v(m.minHr)}\n")
        sb.append("HRV (RMSSD) ${v(m.rmssd, " ms")}\n\n")
        sb.append("Cadence     avg ${v(m.avgCad)}" + (if (s.twoPods) "   L ${v(m.avgCadL)}  R ${v(m.avgCadR)}" else "") + "\n")
        sb.append("Power       avg ${v(m.avgPower, " W")}   max ${v(m.maxPower, " W")} (5 s)\n")
        if (s.twoPods) {
            sb.append("            L ${v(m.avgPowerL, " W")}   R ${v(m.avgPowerR, " W")}\n")
            m.balanceRightPct?.let { sb.append("Balance     L ${100 - it}% / R $it%\n") }
        }
        val dyn = StringBuilder()
        for (mt in s.metrics) {
            val a = mt.mean() ?: continue
            fun f(x: Double?) = if (x == null) "--" else if (mt.decimals == 0) Math.round(x).toString() else String.format(Locale.US, "%.${mt.decimals}f", x)
            dyn.append("${mt.name}  ${f(a)} ${mt.unit}" + (if (s.twoPods && mt.key !in listOf("hum", "temp")) "   L ${f(mt.mean(mt.l))}  R ${f(mt.mean(mt.r))}" else "") + "\n")
        }
        if (s.twoPods) { val g = s.metric("gct"); val l = g?.mean(g.l); val r = g?.mean(g.r); if (l != null && r != null) dyn.append("GCT balance  L ${Math.round(l * 100 / (l + r))}% / R ${100 - Math.round(l * 100 / (l + r))}%\n") }
        if (dyn.isNotEmpty()) sb.append("\nRunning form (averages)\n").append(dyn)
        val tv = text(sb.toString(), 15f); tv.typeface = Typeface.MONOSPACE
    }

    // ------------------------------------------------------------------ SETTINGS
    private fun settingsScreen() {
        text("Settings", 26f, true)
        text("Heart strap: " + (settings.h10Name ?: settings.h10Mac ?: "not chosen"), 18f)
        button("Pick Polar H10", 20f, 56) { requestThen(listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)) { show(Screen.SCAN_H10) } }
        text("Stryd (left foot, or the only one): " + (settings.strydName ?: settings.strydMac ?: "not chosen"), 18f)
        button("Pick Stryd (left)", 20f, 56) { requestThen(listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)) { show(Screen.SCAN_STRYD) } }
        text("Second Stryd (right foot, optional): " + (settings.stryd2Name ?: settings.stryd2Mac ?: "none"), 18f)
        button("Pick second Stryd (right)", 20f, 56) { requestThen(listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)) { show(Screen.SCAN_STRYD2) } }
        if (settings.stryd2Mac != null) button("Remove second Stryd", 18f, 52) { settings.stryd2Mac = null; settings.stryd2Name = null; show(Screen.SETTINGS) }

        var units = settings.units; var gps = settings.gps; var auto = settings.autoPause; var byDist = settings.splitByDistance
        var sms = settings.smsOn; var race = settings.raceMode; var autoUp = settings.autoUpdate
        lateinit var bUnits: Button; lateinit var bGps: Button; lateinit var bAuto: Button; lateinit var bMode: Button; lateinit var bSms: Button; lateinit var bRace: Button; lateinit var bUp: Button
        bUnits = button("Units: " + if (units == Units.MILES) "miles" else "km", 20f, 56) { units = if (units == Units.MILES) Units.KM else Units.MILES; bUnits.text = "Units: " + if (units == Units.MILES) "miles" else "km" }
        bGps = button("Record GPS: " + onOff(gps), 20f, 56) { gps = !gps; bGps.text = "Record GPS: " + onOff(gps) }
        bAuto = button("Auto-pause: " + onOff(auto), 20f, 56) { auto = !auto; bAuto.text = "Auto-pause: " + onOff(auto) }

        bUp = button("Auto-update from GitHub: " + onOff(autoUp), 20f, 56) { autoUp = !autoUp; bUp.text = "Auto-update from GitHub: " + onOff(autoUp) }
        text("IMS server (home network)", 20f, true)
        val server = field("Server address", settings.server)
        val pin = field("IMS PIN (stored on this phone only)", settings.pin, pwd = true)
        val keep = field("Days to keep a run on the phone after it is synced", settings.keepDays.toString(), number = true)
        bRace = button("Race mode: " + onOff(race), 20f, 56) { race = !race; bRace.text = "Race mode: " + onOff(race) }
        text("Race mode turns syncing off. You still switch the phone's cellular on and Wi-Fi and mobile data off yourself, in the phone's own settings.", 14f)

        text("Split texts", 22f, true)
        bSms = button("Send split texts: " + onOff(sms), 20f, 56) { sms = !sms; bSms.text = "Send split texts: " + onOff(sms) }
        val rec = field("Phone numbers (1 to 5, separated by commas)", settings.smsRecipients.joinToString(", "))
        bMode = button("Split by: " + if (byDist) "distance" else "time", 20f, 56) { byDist = !byDist; bMode.text = "Split by: " + if (byDist) "distance" else "time" }
        val len = field("Split length in miles/km (for example 1 or 2.5)", settings.splitLength.toString())
        val mins = field("or every N minutes (when splitting by time)", settings.splitMinutes.toString())
        text("Include in each text (in this order):", 18f)
        val chosen = settings.smsFields.toMutableList()
        val boxes = SmsField.values().map { f ->
            CheckBox(this).apply { text = f.label; textSize = 18f; setTextColor(Color.BLACK); isChecked = f in chosen }.also { root.addView(it) } to f
        }
        val warn = text("", 16f)
        fun selected() = boxes.filter { it.first.isChecked }.map { it.second }
        fun updateWarn() {
            val d = SmsMessage.warnIfTooLong(selected(), units, byDist)
            warn.text = if (d.isEmpty()) "" else "Too long for one text. Will be left out: " + d.joinToString { it.label }
        }
        boxes.forEach { it.first.setOnCheckedChangeListener { _, _ -> updateWarn() } }
        updateWarn()
        button("Send a test text", 20f, 56) {
            requestThen(listOf(Manifest.permission.SEND_SMS)) {
                val nums = rec.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(5)
                SmsSender(this).send("IMS Run Logger test text", nums) { ok, d -> toast(if (ok) "Test text sent" else "Test text failed: $d") }
            }
        }

        button("Save settings", 22f, 64) {
            settings.units = units; settings.gps = gps; settings.autoPause = auto; settings.server = server.text.toString(); settings.pin = pin.text.toString()
            settings.keepDays = keep.text.toString().toIntOrNull()?.coerceIn(0, 3650) ?: 30
            settings.raceMode = race; settings.smsOn = sms; settings.autoUpdate = autoUp
            settings.smsRecipients = rec.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            settings.splitByDistance = byDist
            settings.splitLength = len.text.toString().toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
            settings.splitMinutes = mins.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: 10
            settings.smsFields = selected()
            toast("Saved"); show(Screen.HOME)
        }
        button("Sync now") { if (SyncWorker.onWifi(this)) { SyncWorker.syncNow(this); toast("Syncing in the background") } else toast("Not on Wi-Fi") }
        button("Export all to USB folder") {
            Thread {
                val out = exportAll()
                ui.post { toast(if (out != null) "Saved ${out.name}. Find it over USB in Android/data/org.ims.runlogger/files/export" else "Export failed") }
            }.start()
        }
        button("Back") { show(Screen.HOME) }
    }
    private fun onOff(b: Boolean) = if (b) "ON" else "off"

    private fun exportAll(): File? = try {
        val base = getExternalFilesDir(null) ?: filesDir
        val dir = File(base, "export").also { it.mkdirs() }
        val out = File(dir, "ims-runs-" + Storage.stamp(System.currentTimeMillis()) + ".zip")
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            for (f in (Storage.runsDir(this).listFiles() ?: emptyArray()).filter { it.name.endsWith(".fit") || it.name.endsWith(".raw.jsonl") }) {
                z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
        }
        out
    } catch (e: Exception) { null }

    // ------------------------------------------------------------------ SCAN
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanCb: ScanCallback? = null

    @SuppressLint("MissingPermission")
    private fun scan(role: String) {
        text(when (role) { "h10" -> "Pick your Polar H10"; "stryd2" -> "Pick your RIGHT-foot Stryd"; else -> "Pick your Stryd (left foot)" }, 26f, true)
        text(if (role == "h10") "Put the strap on with wet electrodes. It only sends when worn." else "Walk a few steps with the Stryd on your shoe, and make sure your watch is not connected to it over Bluetooth.", 18f)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { root.addView(it) }
        val seen = HashSet<String>()
        stopScan()
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) { text("Bluetooth is off. Turn it on and try again.", 20f); button("Back") { show(Screen.SETTINGS) }; return }
        scanner = adapter.bluetoothLeScanner
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val addr = r.device.address
                val name = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (!seen.add(addr)) return
                if ((role == "stryd" && addr == settings.stryd2Mac) || (role == "stryd2" && addr == settings.strydMac)) return    // already chosen for the other foot
                if (role == "h10" && !name.contains("H10", true) && !name.contains("Polar", true) && r.scanRecord?.serviceUuids?.contains(ParcelUuid(BleSensor.HR_SVC)) != true) return
                ui.post {
                    list.addView(Button(this@MainActivity).apply {
                        text = "$name\n$addr"; textSize = 20f; isAllCaps = false; setTextColor(Color.BLACK)
                        background = GradientDrawable().apply { setColor(Color.WHITE); setStroke(dp(2), Color.BLACK) }
                        setOnClickListener {
                            when (role) { "h10" -> { settings.h10Mac = addr; settings.h10Name = name }; "stryd2" -> { settings.stryd2Mac = addr; settings.stryd2Name = name }; else -> { settings.strydMac = addr; settings.strydName = name } }
                            stopScan(); toast("Saved $name"); show(Screen.SETTINGS)
                        }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply { topMargin = dp(6) })
                }
            }
        }
        scanCb = cb
        // TODO-VERIFY: Stryd advertising. If it does not show up, the filter is dropped for it (no filter used here at all for simplicity).
        scanner?.startScan(emptyList<ScanFilter>(), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        ui.postDelayed({ stopScan() }, 30_000)
        button("Back") { stopScan(); show(Screen.SETTINGS) }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() { try { scanCb?.let { scanner?.stopScan(it) } } catch (_: Exception) { }; scanCb = null }

    // ------------------------------------------------------------------ HELP
    private fun help() {
        text("Help", 26f, true)
        text("• The heart strap only sends when it is worn with wet electrodes. Wet the two grey patches on the back before you put it on.", 18f)
        text("• Stryd can usually talk to one Bluetooth device at a time. If this app says \"busy\", make sure your watch is not using Bluetooth for the Stryd (use ANT+ on the watch).", 18f)
        text("• To stop a run, press and HOLD the Stop button.", 18f)
        text("• If the app is closed or the battery dies during a run, the run is rebuilt the next time you open the app. You lose at most 10 seconds.", 18f)
        text("• Runs are copied to your home computer (the ClawBox) automatically when you are on home Wi-Fi. Nothing is ever sent anywhere else.", 18f)
        text("• Files are on the phone under Android/data/org.ims.runlogger/files/runs (visible over USB).", 18f)
        button("Back") { show(Screen.HOME) }
    }
}
