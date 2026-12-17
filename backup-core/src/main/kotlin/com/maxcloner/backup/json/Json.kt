package com.maxcloner.backup.json

import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode

/**
 * Small dependency-free JSON reader/writer (the real org.json only exists on Android).
 * Values are Map<String, Any?> / List<Any?> / String / Long / Double / Boolean / null.
 * Output key order follows the map's iteration order, so use LinkedHashMap for stable output.
 */
object Json {
    private const val MAX_DEPTH = 64

    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> {
        val v = parse(text)
        return v as? Map<String, Any?> ?: throw BackupException(ErrorCode.MANIFEST_INVALID, "JSON object expected")
    }

    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.readValue(0)
        p.skipWs()
        if (p.pos != text.length) throw p.fail("trailing characters")
        return v
    }

    private fun writeValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append((v as Number).toLong())
            is Double -> {
                if (v.isNaN() || v.isInfinite()) throw IllegalArgumentException("non-finite number")
                sb.append(v)
            }
            is Float -> writeValue(sb, v.toDouble())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, x) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k as String)
                    sb.append(':')
                    writeValue(sb, x)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (x in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, x)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported JSON type ${v.javaClass}")
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' || ch == '\u2028' || ch == '\u2029' -> sb.append(String.format("\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var pos = 0

        fun fail(msg: String) = BackupException(ErrorCode.MANIFEST_INVALID, "JSON: $msg at $pos")

        fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t')) pos++
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw fail("too deep")
            skipWs()
            if (pos >= s.length) throw fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> readObject(depth)
                '[' -> readArray(depth)
                '"' -> readString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') readNumber() else throw fail("unexpected '$c'")
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw fail("bad literal")
            pos += word.length
            return v
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            pos++ // {
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return m }
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') throw fail("key expected")
                val k = readString()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw fail("':' expected")
                pos++
                m[k] = readValue(depth + 1)
                skipWs()
                if (pos >= s.length) throw fail("unterminated object")
                when (s[pos++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw fail("',' or '}' expected")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            pos++ // [
            val l = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return l }
            while (true) {
                l.add(readValue(depth + 1))
                skipWs()
                if (pos >= s.length) throw fail("unterminated array")
                when (s[pos++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw fail("',' or ']' expected")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) throw fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw fail("bad escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw fail("bad \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: throw fail("bad \\u escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw fail("bad escape '\\$e'")
                        }
                    }
                    c < ' ' -> throw fail("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun readNumber(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isDouble = false
            if (pos < s.length && s[pos] == '.') {
                isDouble = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isDouble = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val t = s.substring(start, pos)
            return try {
                if (isDouble) t.toDouble() else t.toLong()
            } catch (e: NumberFormatException) {
                throw fail("bad number '$t'")
            }
        }
    }
}
