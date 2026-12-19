package org.ims.runlogger

import android.content.Context
import org.ims.runlogger.core.FitBuilder
import org.ims.runlogger.core.Json
import org.ims.runlogger.core.lng
import org.ims.runlogger.core.int
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Files on the phone: Android/data/org.ims.runlogger/files/runs/ (visible over USB). */
object Storage {
    fun runsDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir     // falls back to private storage if external is missing
        return File(base, "runs").also { it.mkdirs() }
    }
    fun stamp(t: Long): String = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date(t))
    fun rawFile(ctx: Context, stamp: String) = File(runsDir(ctx), "$stamp.raw.jsonl")
    fun fitFile(ctx: Context, stamp: String) = File(runsDir(ctx), "$stamp.fit")
    fun baseName(f: File) = f.name.removeSuffix(".raw.jsonl").removeSuffix(".fit")

    private fun indexFile(ctx: Context) = File(runsDir(ctx), "runs-index.json")   // local list info only, never uploaded

    data class RunInfo(val name: String, val startMs: Long, val durationS: Long, val distM: Double, val avgHr: Int?)

    fun saveIndex(ctx: Context, name: String, r: FitBuilder.Result) {
        val all = readIndexMap(ctx)
        all[name] = mapOf("start" to r.startUnixMs, "dur" to r.timerMs / 1000, "dist" to r.distanceM, "hr" to r.avgHr)
        val tmp = File(runsDir(ctx), "runs-index.json.tmp")
        tmp.writeText(Json.value(mapOf("runs" to all)))
        tmp.renameTo(indexFile(ctx))
    }

    @Suppress("UNCHECKED_CAST")
    private fun readIndexMap(ctx: Context): MutableMap<String, Any?> {
        val f = indexFile(ctx)
        val m = if (f.exists()) try { Json.parseObject(f.readText()) } catch (_: Exception) { null } else null
        return LinkedHashMap((m?.get("runs") as? Map<String, Any?>) ?: emptyMap())
    }

    @Suppress("UNCHECKED_CAST")
    fun listRuns(ctx: Context): List<RunInfo> {
        val idx = readIndexMap(ctx)
        return (runsDir(ctx).listFiles() ?: emptyArray()).filter { it.name.endsWith(".fit") }.map { f ->
            val e = idx[f.name] as? Map<String, Any?>
            RunInfo(f.name, (e?.lng("start")) ?: f.lastModified(), (e?.lng("dur")) ?: 0L, ((e?.get("dist") as? Number)?.toDouble()) ?: 0.0, e?.int("hr"))
        }.sortedByDescending { it.startMs }
    }

    /**
     * Rebuilds a .fit for every .raw.jsonl that has none (the app died mid-run). Skips the file being recorded right now.
     * Returns the names recovered.
     */
    fun recoverUnfinished(ctx: Context, settings: Settings, activeRaw: String?): List<String> {
        val out = ArrayList<String>()
        val dir = runsDir(ctx)
        for (raw in (dir.listFiles() ?: emptyArray()).filter { it.name.endsWith(".raw.jsonl") }) {
            if (raw.name == activeRaw) continue
            val fit = File(dir, baseName(raw) + ".fit")
            if (fit.exists() || raw.length() == 0L) continue
            try {
                val tz = TimeZone.getDefault().getOffset(raw.lastModified()) / 1000
                val tmp = File(dir, fit.name + ".part")
                val r = FitBuilder.build(raw, tmp, tz)
                if (!tmp.renameTo(fit)) throw java.io.IOException("rename failed")
                saveIndex(ctx, fit.name, r)
                out.add(fit.name)
                settings.lastRecovered = "Recovered run from " + SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(r.startUnixMs))
            } catch (e: Exception) {
                // leave the raw file alone; it is still the safe copy
                File(dir, baseName(raw) + ".fit.part").delete()
            }
        }
        return out
    }
}
