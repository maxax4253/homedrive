package com.homedrive.app.core

/**
 * A small JSON reader and writer. HomeDrive answers in plain JSON objects;
 * this keeps the app free of extra libraries (and testable on any JVM).
 *
 * Objects become Map<String, Any?>, arrays List<Any?>, whole numbers Long,
 * other numbers Double.
 */
object Json {
    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.value()
        p.skipSpace()
        if (p.pos != text.length) p.fail("extra text")
        return v
    }

    /** Parses text that must be an object. */
    fun obj(text: String): Map<String, Any?> = asObj(parse(text)) ?: throw JsonException("not an object")

    fun write(value: Any?): String = StringBuilder().also { writeTo(it, value) }.toString()

    private fun writeTo(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v)
            is Double -> sb.append(if (v.isFinite()) v.toString() else "null")
            is Float -> writeTo(sb, v.toDouble())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    quote(sb, k.toString())
                    sb.append(':')
                    writeTo(sb, value)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeTo(sb, item)
                }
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
                c < ' ' || c == '\u2028' || c == '\u2029' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    @Suppress("UNCHECKED_CAST")
    fun asObj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>
}

class JsonException(message: String) : Exception(message)

private class Parser(val s: String) {
    var pos = 0

    fun fail(what: String): Nothing = throw JsonException("$what at $pos")

    fun skipSpace() {
        while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) pos++
    }

    fun value(): Any? {
        skipSpace()
        if (pos >= s.length) fail("unexpected end")
        return when (s[pos]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> num()
        }
    }

    private fun word(w: String, v: Any?): Any? {
        if (!s.startsWith(w, pos)) fail("unexpected text")
        pos += w.length
        return v
    }

    private fun obj(): Map<String, Any?> {
        pos++ // {
        val m = LinkedHashMap<String, Any?>()
        skipSpace()
        if (pos < s.length && s[pos] == '}') {
            pos++
            return m
        }
        while (true) {
            skipSpace()
            if (pos >= s.length || s[pos] != '"') fail("expected a name")
            val k = str()
            skipSpace()
            if (pos >= s.length || s[pos] != ':') fail("expected :")
            pos++
            m[k] = value()
            skipSpace()
            if (pos >= s.length) fail("unexpected end")
            when (s[pos]) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return m
                }
                else -> fail("expected , or }")
            }
        }
    }

    private fun arr(): List<Any?> {
        pos++ // [
        val l = ArrayList<Any?>()
        skipSpace()
        if (pos < s.length && s[pos] == ']') {
            pos++
            return l
        }
        while (true) {
            l.add(value())
            skipSpace()
            if (pos >= s.length) fail("unexpected end")
            when (s[pos]) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return l
                }
                else -> fail("expected , or ]")
            }
        }
    }

    private fun str(): String {
        pos++ // "
        val sb = StringBuilder()
        while (true) {
            if (pos >= s.length) fail("unterminated text")
            val c = s[pos++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= s.length) fail("unterminated text")
                    when (val e = s[pos++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > s.length) fail("bad \\u escape")
                            val hex = s.substring(pos, pos + 4)
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: fail("bad \\u escape"))
                            pos += 4
                        }
                        else -> fail("bad escape")
                    }
                }
                else -> sb.append(c)
            }
        }
    }

    private fun num(): Any {
        val start = pos
        if (pos < s.length && s[pos] == '-') pos++
        var whole = true
        while (pos < s.length) {
            val c = s[pos]
            if (c in '0'..'9') {
                pos++
            } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || (c == '-' && pos > start)) {
                whole = false
                pos++
            } else {
                break
            }
        }
        val t = s.substring(start, pos)
        if (t.isEmpty() || t == "-") fail("expected a value")
        if (whole) t.toLongOrNull()?.let { return it }
        return t.toDoubleOrNull() ?: fail("bad number")
    }
}

fun Map<String, Any?>.str(k: String): String? = this[k] as? String

fun Map<String, Any?>.long(k: String): Long = when (val v = this[k]) {
    is Long -> v
    is Double -> v.toLong()
    else -> 0L
}

fun Map<String, Any?>.double(k: String): Double = when (val v = this[k]) {
    is Double -> v
    is Long -> v.toDouble()
    else -> 0.0
}

fun Map<String, Any?>.bool(k: String): Boolean = this[k] == true

fun Map<String, Any?>.objs(k: String): List<Map<String, Any?>> =
    (this[k] as? List<*>)?.mapNotNull { Json.asObj(it) } ?: emptyList()
