package org.ims.runlogger.core

import java.io.File

/**
 * Deleting a run from the phone: removes the .fit, the .raw.jsonl safety log, any half-built .part file,
 * and the run's entries in runs-index.json and sync-state.json. Only ever touches files named after that run.
 * It never touches the server's copy. The caller must not call this for the run being recorded right now.
 */
object RunDelete {
    class Result(val removed: List<String>, val wasSynced: Boolean)

    fun delete(dir: File, fitName: String): Result {
        require(fitName.endsWith(".fit") && !fitName.contains('/') && !fitName.contains('\\') && !fitName.startsWith(".")) { "bad run name" }
        val stem = fitName.removeSuffix(".fit")
        val state = SyncState(File(dir, "sync-state.json"))
        val fit = File(dir, fitName)
        val wasSynced = fit.exists() && state.isConfirmed(fit)
        val removed = ArrayList<String>()
        for (n in listOf(fitName, "$stem.raw.jsonl", "$fitName.part")) {
            val f = File(dir, n)
            if (f.exists() && f.delete()) removed.add(n)
        }
        if (state.get(fitName) != null) state.remove(fitName)
        // runs-index.json: drop this run's line, write atomically
        val idx = File(dir, "runs-index.json")
        if (idx.exists()) {
            try {
                @Suppress("UNCHECKED_CAST")
                val runs = LinkedHashMap(((Json.parseObject(idx.readText())?.get("runs")) as? Map<String, Any?>) ?: emptyMap())
                if (runs.remove(fitName) != null) {
                    val tmp = File(dir, "runs-index.json.tmp")
                    tmp.writeText(Json.value(mapOf("runs" to runs)))
                    tmp.renameTo(idx)
                }
            } catch (_: Exception) { /* a broken index only affects list details, not the run files */ }
        }
        return Result(removed, wasSynced)
    }
}
