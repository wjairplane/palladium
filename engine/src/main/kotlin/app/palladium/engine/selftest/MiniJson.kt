package app.palladium.engine.selftest

/** A small JSON reader for the self-test plan: objects become Map, arrays List, numbers Double, plus String, Boolean and null. Throws IllegalArgumentException on bad input. */
object MiniJson {
    fun parse(src: String): Any? {
        val p = Reader(src)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i < src.length) p.fail("unexpected text after the value")
        return v
    }

    private class Reader(val s: String) {
        var i = 0
        fun fail(msg: String): Nothing = throw IllegalArgumentException("$msg at character $i")
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(depth: Int): Any? {
            if (depth > 40) fail("nested too deeply")
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else fail("unexpected '$c'")
            }
        }
        fun lit(word: String, v: Any?): Any? { if (!s.startsWith(word, i)) fail("unexpected text"); i += word.length; return v }
        fun num(): Double {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(st, i).toDoubleOrNull() ?: fail("bad number")
        }
        fun str(): String {
            i++   // opening quote
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("unterminated string")
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            '"', '\\', '/' -> sb.append(e)
                            'u' -> { if (i + 4 > s.length) fail("bad escape"); sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("bad escape")); i += 4 }
                            else -> fail("bad escape")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun arr(depth: Int): List<Any?> {
            i++; val out = ArrayList<Any?>()
            ws(); if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                ws(); out.add(value(depth + 1)); ws()
                if (i >= s.length) fail("unterminated array")
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; return out }
                fail("expected ',' or ']'")
            }
        }
        fun obj(depth: Int): Map<String, Any?> {
            i++; val out = LinkedHashMap<String, Any?>()
            ws(); if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws(); if (i >= s.length || s[i] != '"') fail("expected a key")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') fail("expected ':'")
                i++; ws(); out[k] = value(depth + 1); ws()
                if (i >= s.length) fail("unterminated object")
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return out }
                fail("expected ',' or '}'")
            }
        }
    }
}
