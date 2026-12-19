package org.ims.runlogger

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import org.ims.runlogger.core.Fmt
import org.ims.runlogger.core.RunSeries
import org.ims.runlogger.core.Units

/**
 * Four stacked graphs (heart rate, pace, cadence, power) on one shared time axis, black on white for E-ink.
 * Touch or drag anywhere to move the cursor; the owner shows the numbers at the cursor.
 * Pace is drawn as a 5 s average so it is readable; the numbers shown at the cursor use the same average.
 * With two pods, the left foot is a solid line and the right foot a dashed line.
 */
class RunChartView(ctx: Context, private val s: RunSeries, private val units: Units, private val page: Int, private val onCursor: (Int) -> Unit) : View(ctx) {
    var cursor = 0
        set(v) { field = v.coerceIn(0, maxOf(0, s.n - 1)); invalidate() }

    val paceSmooth: DoubleArray = RunSeries.smooth(s.speed, 5)

    private class Chart(val title: String, val lines: List<DoubleArray>, val dashed: List<Boolean>, val fmt: (Double) -> String, val invert: Boolean = false)
    private val charts: List<Chart> = if (page == 1) run {
        val two = s.twoPods
        listOf("gct", "vo", "fp", "lss", "ilr", "vr").mapNotNull { k -> s.metric(k) }.map { m ->
            val dec = m.decimals
            val f: (Double) -> String = { v -> if (dec == 0) Math.round(v).toString() else String.format(java.util.Locale.US, "%.${dec}f", v) }
            if (two) Chart("${m.name} (${m.unit})  solid = left, dashed = right", listOf(m.l, m.r), listOf(false, true), f)
            else Chart("${m.name} (${m.unit})", listOf(m.avg), listOf(false), f)
        }
    } else run {
        val hr = s.asDoubles(s.hr)
        val two = s.twoPods
        listOf(
            Chart("Heart rate (bpm)", listOf(hr), listOf(false), { Math.round(it).toString() }),
            Chart("Pace (per ${units.label})", listOf(paceSmooth), listOf(false), { Fmt.pace(it, units) }, invert = true),
            if (two) Chart("Cadence (steps/min)  solid = left, dashed = right", listOf(s.asDoubles(s.cadL), s.asDoubles(s.cadR)), listOf(false, true), { Math.round(it).toString() })
            else Chart("Cadence (steps/min)", listOf(s.asDoubles(s.cad)), listOf(false), { Math.round(it).toString() }),
            if (two) Chart("Power (W)  solid = left, dashed = right", listOf(s.asDoubles(s.pwL), s.asDoubles(s.pwR)), listOf(false, true), { Math.round(it).toString() })
            else Chart("Power (W)", listOf(s.asDoubles(s.pw)), listOf(false), { Math.round(it).toString() }),
        )
    }

    private fun dp(n: Float) = n * resources.displayMetrics.density
    private val chartH = dp(120f)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = dp(2f) }
    private val dash = Paint(line).apply { pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(5f)), 0f) }
    private val axis = Paint().apply { color = Color.BLACK; strokeWidth = dp(1f) }
    private val cur = Paint().apply { color = Color.BLACK; strokeWidth = dp(3f) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = dp(14f) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = dp(12f) }
    private val left = dp(8f); private val right = dp(8f); private val topPad = dp(20f)

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (charts.size * (chartH + topPad) + dp(24f)).toInt())
    }

    private fun xOf(i: Int): Float = left + (width - left - right) * (if (s.n > 1) i.toFloat() / (s.n - 1) else 0f)

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        for ((k, ch) in charts.withIndex()) {
            val top = k * (chartH + topPad) + topPad; val bot = top + chartH
            c.drawText(ch.title, left, top - dp(5f), label)
            c.drawRect(left, top, width - right, bot, Paint(axis).apply { style = Paint.Style.STROKE })
            var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
            for (l in ch.lines) for (v in l) if (!v.isNaN()) { if (v < lo) lo = v; if (v > hi) hi = v }
            if (lo > hi) { c.drawText("no data", left + dp(6f), top + dp(20f), small); continue }
            if (hi - lo < 1e-9) { hi += 1.0; lo -= 1.0 }
            val pad = (hi - lo) * 0.08; lo -= pad; hi += pad
            fun yOf(v: Double): Float { val f = ((v - lo) / (hi - lo)).toFloat(); return if (ch.invert) top + f * chartH else bot - f * chartH }
            // range labels (for pace the fast end is at the top)
            c.drawText(ch.fmt(if (ch.invert) lo else hi), width - right - dp(46f), top + dp(13f), small)
            c.drawText(ch.fmt(if (ch.invert) hi else lo), width - right - dp(46f), bot - dp(3f), small)
            for ((li, l) in ch.lines.withIndex()) {
                val p = Path(); var pen = false
                for (i in l.indices) {
                    val v = l[i]
                    if (v.isNaN()) { pen = false; continue }
                    val x = xOf(i); val y = yOf(v)
                    if (!pen) { p.moveTo(x, y); pen = true } else p.lineTo(x, y)
                }
                c.drawPath(p, if (ch.dashed[li]) dash else line)
            }
            c.drawLine(xOf(cursor), top, xOf(cursor), bot, cur)
        }
        // time axis
        val y = charts.size * (chartH + topPad) + dp(16f)
        c.drawText("0:00", left, y, small)
        val endTxt = Fmt.clock((s.n - 1).toLong()); c.drawText(endTxt, width - right - small.measureText(endTxt), y, small)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val f = ((e.x - left) / (width - left - right)).coerceIn(0f, 1f)
                cursor = Math.round(f * (s.n - 1)); onCursor(cursor)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}
