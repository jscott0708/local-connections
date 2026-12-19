package org.ims.runlogger.core

/**
 * Tiny JSON writer/reader for our own flat records (no org.json so it also runs in plain JVM tests).
 * Values: String, Long/Int, Double, Boolean, null, List<Number>, List<String>.
 */
object Json {
    fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append(String.format("\\u%04x", c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    fun value(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean -> v.toString()
        is Int, is Long -> v.toString()
        is Double -> if (v.isNaN() || v.isInfinite()) "null" else trimDouble(v)
        is List<*> -> v.joinToString(",", "[", "]") { value(it) }
        is Map<*, *> -> v.entries.filter { it.value != null }.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + value(it.value) }
        else -> quote(v.toString())
    }

    private fun trimDouble(d: Double): String {
        val s = java.math.BigDecimal(d).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        return s
    }

    fun obj(vararg pairs: Pair<String, Any?>): String =
        pairs.filter { it.second != null }.joinToString(",", "{", "}") { quote(it.first) + ":" + value(it.second) }

    /** Parses one flat object. Returns null for a damaged/partial line (e.g. cut off by a crash). */
    fun parseObject(line: String): Map<String, Any?>? {
        val p = Parser(line)
        return try {
            p.ws(); val m = p.readObject(); p.ws()
            if (p.i != line.length) null else m
        } catch (e: Exception) { null }
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun expect(c: Char) { if (i >= s.length || s[i] != c) throw IllegalStateException("expected $c at $i"); i++ }
        fun readObject(): Map<String, Any?> {
            expect('{'); ws()
            val m = LinkedHashMap<String, Any?>()
            if (peek() == '}') { i++; return m }
            while (true) {
                ws(); val k = readString(); ws(); expect(':'); ws()
                m[k] = readValue(); ws()
                when (peek()) { ',' -> i++; '}' -> { i++; return m }; else -> throw IllegalStateException("bad object") }
            }
        }
        fun peek(): Char = if (i < s.length) s[i] else throw IllegalStateException("eof")
        fun readValue(): Any? = when (val c = peek()) {
            '"' -> readString()
            '[' -> readArray()
            '{' -> readObject()
            't' -> { lit("true"); true }
            'f' -> { lit("false"); false }
            'n' -> { lit("null"); null }
            else -> if (c == '-' || c.isDigit()) readNumber() else throw IllegalStateException("bad value")
        }
        fun lit(w: String) { if (!s.startsWith(w, i)) throw IllegalStateException("bad literal"); i += w.length }
        fun readArray(): List<Any?> {
            expect('['); ws()
            val l = ArrayList<Any?>()
            if (peek() == ']') { i++; return l }
            while (true) {
                ws(); l.add(readValue()); ws()
                when (peek()) { ',' -> i++; ']' -> { i++; return l }; else -> throw IllegalStateException("bad array") }
            }
        }
        fun readNumber(): Any {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(st, i)
            if (t.isEmpty() || t == "-") throw IllegalStateException("bad number")
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLong()
        }
        fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalStateException("unterminated string")
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) throw IllegalStateException("bad escape")
                    when (val e = s[i++]) {
                        'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        'u' -> { if (i + 4 > s.length) throw IllegalStateException("bad unicode"); sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                } else sb.append(c)
            }
        }
    }
}

fun Map<String, Any?>.num(k: String): Double? = (this[k] as? Number)?.toDouble()
fun Map<String, Any?>.int(k: String): Int? = (this[k] as? Number)?.toInt()
fun Map<String, Any?>.lng(k: String): Long? = (this[k] as? Number)?.toLong()
fun Map<String, Any?>.str(k: String): String? = this[k] as? String
