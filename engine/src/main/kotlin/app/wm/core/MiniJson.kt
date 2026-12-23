package app.wm.core

/**
 * a tiny JSON reader/writer, pure Kotlin so the core config code runs
 * on a desktop JVM in tests as well as on Android.
 *
 * Reader output: Map<String, Any?>, List<Any?>, String, Double, Boolean, null.
 * Writer input: the same, plus Int/Long and [RawJson] (already-serialized JSON).
 */
class RawJson(val json: String)

object MiniJson {

    fun parseObject(text: String): Map<String, Any?>? {
        return try {
            @Suppress("UNCHECKED_CAST")
            parse(text) as? Map<String, Any?>
        } catch (_: Exception) {
            null
        }
    }

    fun parse(text: String): Any? {
        val r = Reader(text)
        r.ws()
        val v = r.value()
        r.ws()
        if (r.i != text.length) throw IllegalArgumentException("Trailing data at ${r.i}")
        return v
    }

    private class Reader(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("Unexpected end")
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) throw IllegalArgumentException("Bad literal at $i")
            i += word.length
            return v
        }

        private fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDoubleOrNull() ?: throw IllegalArgumentException("Bad number at $start")
        }

        private fun str(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) break
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun arr(): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out.add(value())
                ws()
                if (i >= s.length) throw IllegalArgumentException("Unterminated array")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> throw IllegalArgumentException("Bad array at ${i - 1}")
                }
            }
        }

        private fun obj(): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') throw IllegalArgumentException("Expected key at $i")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("Expected ':' at $i")
                i++
                out[k] = value()
                ws()
                if (i >= s.length) throw IllegalArgumentException("Unterminated object")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("Bad object at ${i - 1}")
                }
            }
        }
    }

    fun write(v: Any?, indent: String = ""): String {
        val sb = StringBuilder()
        write(sb, v, indent, 0)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, v: Any?, indent: String, depth: Int) {
        val nl = if (indent.isEmpty()) "" else "\n"
        fun pad(d: Int) { if (indent.isNotEmpty()) repeat(d) { sb.append(indent) } }
        when (v) {
            null -> sb.append("null")
            is RawJson -> sb.append(v.json)
            is String -> quote(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v.toString())
            is Double -> if (v == Math.floor(v) && !v.isInfinite() && Math.abs(v) < 1e15) sb.append(v.toLong()) else sb.append(v)
            is Number -> sb.append(v.toString())
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append('{').append(nl)
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',').append(nl)
                    first = false
                    pad(depth + 1)
                    quote(sb, k.toString())
                    sb.append(if (indent.isEmpty()) ":" else ": ")
                    write(sb, value, indent, depth + 1)
                }
                sb.append(nl)
                pad(depth)
                sb.append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append('[').append(nl)
                v.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',').append(nl)
                    pad(depth + 1)
                    write(sb, item, indent, depth + 1)
                }
                sb.append(nl)
                pad(depth)
                sb.append(']')
            }
            else -> quote(sb, v.toString())
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }
}
