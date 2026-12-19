package org.ims.runlogger.core

/** GSM 03.38 (7-bit SMS) helpers. One SMS = 160 septets; extension characters such as | ^ { } [ ] ~ \ and the euro sign count as 2. */
object Gsm {
    private const val BASIC = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001bÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val EXT = "^{}\\[~]|€"

    fun septets(s: String): Int { var n = 0; for (c in s) n += if (c in EXT) 2 else 1; return n }
    fun isGsm(s: String) = s.all { it in BASIC || it in EXT }

    /** Replaces anything that is not a GSM character (curly quotes, dashes, emoji) with a plain equivalent or '?'. */
    fun sanitize(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val cp = s.codePointAt(i); i += Character.charCount(cp)
            when {
                c in BASIC && c != '\u001b' || c in EXT -> sb.append(c)
                c == '\u2018' || c == '\u2019' -> sb.append('\'')
                c == '\u201C' || c == '\u201D' -> sb.append('"')
                c == '\u2013' || c == '\u2014' -> sb.append('-')
                c == '\u00A0' -> sb.append(' ')
                else -> sb.append('?')
            }
        }
        return sb.toString()
    }
}

enum class SmsField(val label: String) {
    SPLIT_NUMBER("Split number"), TOTAL_DISTANCE("Total distance"), ELAPSED("Elapsed time"), SPLIT_TIME("Split time"),
    SPLIT_PACE("Split pace"), AVG_PACE("Average pace"), HR("Current HR"), SPLIT_HR("Split avg HR"), SPLIT_POWER("Split avg power"),
    CADENCE("Cadence"), PHONE_BATTERY("Phone battery %"), SENSOR_BATTERY("Sensor battery %"), GPS_LINK("GPS link"),
}

data class SmsContext(
    val units: Units, val byDistance: Boolean,
    val phoneBatteryPct: Int? = null, val h10BatteryPct: Int? = null, val strydBatteryPct: Int? = null,
    val lat: Double? = null, val lon: Double? = null, val gpsOn: Boolean = false,
)

object SmsMessage {
    const val MAX_SEPTETS = 160
    const val SEP = " | "

    class Built(val text: String, val dropped: List<SmsField>)

    private fun token(f: SmsField, s: Split, c: SmsContext): String? = when (f) {
        SmsField.SPLIT_NUMBER -> if (c.byDistance) "${c.units.label.replaceFirstChar { it.uppercase() }} ${s.number}" else "#${s.number}"
        SmsField.TOTAL_DISTANCE -> String.format(java.util.Locale.US, "%.1f%s", c.units.fromMeters(s.totalDistM), c.units.label)
        SmsField.ELAPSED -> Fmt.clock(s.timerMs / 1000, forceHours = true)
        SmsField.SPLIT_TIME -> "split " + Fmt.clock(s.splitMs / 1000)
        SmsField.SPLIT_PACE -> if (s.splitMs > 0 && s.splitDistM > 0) "pace " + Fmt.pace(s.splitDistM / (s.splitMs / 1000.0), c.units) else null
        SmsField.AVG_PACE -> if (s.timerMs > 0 && s.totalDistM > 0) "avg " + Fmt.pace(s.totalDistM / (s.timerMs / 1000.0), c.units) else null
        SmsField.HR -> s.currentHr?.let { "HR $it" }
        SmsField.SPLIT_HR -> s.avgHr?.let { "avgHR $it" }
        SmsField.SPLIT_POWER -> s.avgPower?.let { "${it}W" }
        SmsField.CADENCE -> s.cadenceSpm?.let { "cad $it" }
        SmsField.PHONE_BATTERY -> c.phoneBatteryPct?.let { "ph $it%" }
        SmsField.SENSOR_BATTERY -> listOfNotNull(c.h10BatteryPct?.let { "H10 $it%" }, c.strydBatteryPct?.let { "Stryd $it%" }).takeIf { it.isNotEmpty() }?.joinToString(" ")
        SmsField.GPS_LINK -> if (c.gpsOn && c.lat != null && c.lon != null) String.format(java.util.Locale.US, "maps.google.com/?q=%.5f,%.5f", c.lat, c.lon) else null
    }

    /** Builds the text in the order the user chose. Too long: drops fields from the end of the list until it fits. */
    fun build(s: Split, fields: List<SmsField>, c: SmsContext): Built {
        val toks = ArrayList<Pair<SmsField, String>>()
        for (f in fields) token(f, s, c)?.let { toks.add(f to Gsm.sanitize(it)) }
        val dropped = ArrayList<SmsField>()
        fun text() = toks.joinToString(SEP) { it.second }
        while (toks.size > 1 && Gsm.septets(text()) > MAX_SEPTETS) { dropped.add(0, toks.removeAt(toks.size - 1).first) }
        var t = text()
        if (Gsm.septets(t) > MAX_SEPTETS) { t = t.take(MAX_SEPTETS - 3) + "..."; }
        return Built(t, dropped)
    }

    /** Fields the user ticked that are not available (no HR strap, GPS off) are skipped silently; this lists which ones would be dropped for length with a typical split. */
    fun warnIfTooLong(fields: List<SmsField>, units: Units, byDistance: Boolean): List<SmsField> {
        val sample = Split(37, 59546.0, (6 * 3600 + 12 * 60 + 5) * 1000L, 581000L, 1609.344, 142, 228, 143, 172)
        val ctx = SmsContext(units, byDistance, 71, 80, 55, 40.12345, -74.12345, true)
        return build(sample, fields, ctx).dropped
    }

    /** One short message for splits that could not be sent in time, e.g. "Mi 35-36 missed: 9:40, 9:48". */
    fun catchUp(label: String, firstNumber: Int, lastNumber: Int, splitSeconds: List<Long>): String {
        val range = if (firstNumber == lastNumber) "$firstNumber" else "$firstNumber-$lastNumber"
        val head = "$label $range missed: "
        val sb = StringBuilder(head)
        for ((i, sec) in splitSeconds.withIndex()) {
            val part = (if (i > 0) ", " else "") + Fmt.clock(sec)
            if (Gsm.septets(sb.toString() + part) > MAX_SEPTETS) break
            sb.append(part)
        }
        return Gsm.sanitize(sb.toString())
    }
}

/**
 * Pending split texts. A send attempt asks [plan]: newest split first, then one catch-up text for older ones.
 * The caller reports each result with [ack] (sent) or leaves it queued; [retryDelayMs] is 2 minutes.
 */
class SmsQueue {
    data class Pending(val number: Int, val text: String, val label: String, val splitSeconds: Long)
    data class Out(val text: String, val covers: List<Int>)

    companion object { const val RETRY_DELAY_MS = 120_000L }

    private val pending = ArrayList<Pending>()
    val size get() = pending.size
    var retryAtMs: Long = 0L

    fun enqueue(p: Pending) { pending.add(p) }

    fun plan(): List<Out> {
        if (pending.isEmpty()) return emptyList()
        val newest = pending.maxByOrNull { it.number }!!
        val out = ArrayList<Out>()
        out.add(Out(newest.text, listOf(newest.number)))
        val older = pending.filter { it.number != newest.number }.sortedBy { it.number }
        if (older.isNotEmpty()) {
            out.add(Out(SmsMessage.catchUp(older.first().label, older.first().number, older.last().number, older.map { it.splitSeconds }), older.map { it.number }))
        }
        return out
    }

    fun ack(numbers: List<Int>) { pending.removeAll { it.number in numbers } }
    fun failed(nowMs: Long) { retryAtMs = nowMs + RETRY_DELAY_MS }
    fun retryDue(nowMs: Long) = pending.isNotEmpty() && nowMs >= retryAtMs
}
