package app.palladium.engine.js

import java.util.regex.Matcher
import java.util.regex.Pattern

class JSRegExp(proto: JSObject?, val source: String, val flags: String, val pattern: Pattern, val groupNames: List<String?>) : JSObject(proto) {
    override val className get() = "RegExp"
    val global get() = 'g' in flags
    val sticky get() = 'y' in flags
    val unicode get() = 'u' in flags || 'v' in flags
    val hasIndices get() = 'd' in flags
}

/** Translates JavaScript regular expression syntax to java.util.regex. */
object RegexTranslator {
    private const val WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    private const val LT = "\\n\\r\\u2028\\u2029"

    class Result(val pattern: String, val groupNames: List<String?>, val flags: Int)

    fun translate(src: String, flags: String): Result {
        val unicode = 'u' in flags || 'v' in flags
        val dotAll = 's' in flags
        val multiline = 'm' in flags
        val out = StringBuilder()
        val names = ArrayList<String?>()
        // first pass: collect group names in order (for \k and numbering)
        run {
            var i = 0; var inClass = false
            while (i < src.length) {
                val c = src[i]
                if (c == '\\') { i += 2; continue }
                if (inClass) { if (c == ']') inClass = false; i++; continue }
                if (c == '[') { inClass = true; i++; continue }
                if (c == '(') {
                    if (i + 1 < src.length && src[i + 1] == '?') {
                        if (i + 2 < src.length && src[i + 2] == '<' && i + 3 < src.length && src[i + 3] != '=' && src[i + 3] != '!') { val e = src.indexOf('>', i); names.add(src.substring(i + 3, e)) }
                    } else names.add(null)
                }
                i++
            }
        }
        val nameMap = HashMap<String, String>()
        names.forEachIndexed { idx, n -> if (n != null) nameMap[n] = "g${idx + 1}x" }
        var i = 0
        var groupIdx = 0
        val totalGroups = names.size
        fun hex(s: String) = s.toIntOrNull(16)
        while (i < src.length) {
            val c = src[i]
            when (c) {
                '\\' -> { i = escape(src, i, out, unicode, false, nameMap, totalGroups); continue }
                '[' -> { i = charClass(src, i, out, unicode); continue }
                '.' -> { out.append(if (dotAll) "[\\s\\S]" else "[^$LT]"); i++; continue }
                '^' -> { out.append(if (multiline) "(?:^|(?<=[$LT]))" else "^"); i++; continue }
                '$' -> { out.append(if (multiline) "(?:\\z|(?=[$LT]))" else "\\z"); i++; continue }
                '(' -> {
                    if (src.startsWith("(?<", i) && i + 3 < src.length && src[i + 3] != '=' && src[i + 3] != '!') {
                        val e = src.indexOf('>', i); val nm = src.substring(i + 3, e); groupIdx++
                        out.append("(?<").append(nameMap[nm] ?: "g${groupIdx}x").append('>')
                        i = e + 1; continue
                    }
                    if (!src.startsWith("(?", i)) groupIdx++
                    // inline modifiers (?i:...) supported by Java as-is
                    out.append(c); i++; continue
                }
                '{' -> {
                    // quantifier only if {n}, {n,}, {n,m}
                    val m = QUANT.find(src.substring(i))
                    if (m != null && out.isNotEmpty()) { out.append(m.value); i += m.value.length; continue }
                    out.append("\\{"); i++; continue
                }
                '}' -> { out.append("\\}"); i++; continue }
                ']' -> { out.append("\\]"); i++; continue }
                else -> { out.append(c); i++ }
            }
        }
        var f = 0
        if ('i' in flags) { f = f or Pattern.CASE_INSENSITIVE; if (unicode) f = f or Pattern.UNICODE_CASE }
        return Result(out.toString(), names, f)
    }

    private fun appendCp(out: StringBuilder, cp: Int) {
        if (cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code || cp in '0'.code..'9'.code) out.appendCodePoint(cp)
        else out.append("\\x{").append(Integer.toHexString(cp)).append('}')
    }

    /** Translate escape at src[i]=='\\'. Returns next index. */
    private fun escape(src: String, i0: Int, out: StringBuilder, unicode: Boolean, inClass: Boolean, nameMap: Map<String, String>, totalGroups: Int): Int {
        var i = i0 + 1
        if (i >= src.length) { out.append("\\\\"); return i }
        val c = src[i]
        when (c) {
            'd', 'D', 'w', 'W' -> { out.append('\\').append(c); return i + 1 }
            's' -> { out.append(if (inClass) WS else "[$WS]"); return i + 1 }
            'S' -> { out.append("[^$WS]"); return i + 1 }
            'b' -> { if (inClass) out.append("\\x{8}") else out.append("(?:(?<=[A-Za-z0-9_])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])(?=[A-Za-z0-9_]))"); return i + 1 }
            'B' -> { out.append("(?:(?<=[A-Za-z0-9_])(?=[A-Za-z0-9_])|(?<![A-Za-z0-9_])(?![A-Za-z0-9_]))"); return i + 1 }
            'n' -> { out.append("\\n"); return i + 1 }
            'r' -> { out.append("\\r"); return i + 1 }
            't' -> { out.append("\\t"); return i + 1 }
            'f' -> { out.append("\\f"); return i + 1 }
            'v' -> { out.append("\\x{b}"); return i + 1 }
            '0' -> { if (i + 1 < src.length && src[i + 1].isDigit() && !unicode) { var v = 0; var k = i; var n = 0; while (k < src.length && n < 3 && src[k] in '0'..'7') { v = v * 8 + (src[k] - '0'); k++; n++ }; appendCp(out, v); return k }; out.append("\\x{0}"); return i + 1 }
            'c' -> { if (i + 1 < src.length && src[i + 1].isLetter()) { appendCp(out, src[i + 1].code % 32); return i + 2 }; out.append("\\\\c"); return i + 1 }
            'x' -> { val h = if (i + 2 < src.length) src.substring(i + 1, i + 3).toIntOrNull(16) else null; if (h != null) { appendCp(out, h); return i + 3 }; out.append('x'); return i + 1 }
            'u' -> {
                if (i + 1 < src.length && src[i + 1] == '{' && unicode) { val e = src.indexOf('}', i); val cp = src.substring(i + 2, e).toInt(16); appendCp(out, cp); return e + 1 }
                val h = if (i + 4 < src.length + 0 && i + 5 <= src.length) src.substring(i + 1, i + 5).toIntOrNull(16) else null
                if (h != null) {
                    // surrogate pair in unicode mode
                    if (unicode && h in 0xD800..0xDBFF && src.startsWith("\\u", i + 5)) { val lo = src.substring(i + 7, minOf(i + 11, src.length)).toIntOrNull(16); if (lo != null && lo in 0xDC00..0xDFFF) { appendCp(out, Character.toCodePoint(h.toChar(), lo.toChar())); return i + 11 } }
                    appendCp(out, h); return i + 5
                }
                out.append('u'); return i + 1
            }
            'p', 'P' -> {
                if (unicode && i + 1 < src.length && src[i + 1] == '{') {
                    val e = src.indexOf('}', i); val body = src.substring(i + 2, e)
                    out.append('\\').append(c).append('{').append(mapProperty(body)).append('}')
                    return e + 1
                }
                out.append(c); return i + 1
            }
            'k' -> {
                if (i + 1 < src.length && src[i + 1] == '<') { val e = src.indexOf('>', i); val nm = src.substring(i + 2, e); val m = nameMap[nm]; if (m != null) { out.append("\\k<").append(m).append('>'); return e + 1 } }
                out.append('k'); return i + 1
            }
            in '1'..'9' -> {
                var k = i; while (k < src.length && src[k].isDigit()) k++
                val n = src.substring(i, k).toInt()
                if (!inClass && n <= totalGroups) { out.append("(?:\\").append(n).append(")"); return k }
                // legacy octal / identity escape
                if (c <= '7') { var v = 0; var j = i; var cnt = 0; while (j < src.length && cnt < 3 && src[j] in '0'..'7') { v = v * 8 + (src[j] - '0'); j++; cnt++ }; appendCp(out, v); return j }
                out.append(c); return i + 1
            }
            else -> {
                val cp = src.codePointAt(i)
                if (Character.isLetterOrDigit(cp)) out.appendCodePoint(cp) else appendCp(out, cp)
                return i + Character.charCount(cp)
            }
        }
    }

    private fun mapProperty(body: String): String {
        val (k, v) = if (body.contains('=')) body.substringBefore('=') to body.substringAfter('=') else "" to body
        return when (k) {
            "Script", "sc", "Script_Extensions", "scx" -> "Is$v"
            "General_Category", "gc" -> v
            else -> when (v) {
                "Letter" -> "L"; "Lowercase_Letter" -> "Ll"; "Uppercase_Letter" -> "Lu"; "Number" -> "N"; "Decimal_Number" -> "Nd"; "Punctuation" -> "P"; "Symbol" -> "S"; "Mark" -> "M"; "Separator" -> "Z"; "Other" -> "C"
                "Alphabetic", "Alpha" -> "IsAlphabetic"; "White_Space" -> "IsWhite_Space"; "Emoji", "Emoji_Presentation", "Extended_Pictographic" -> "IsEmoji"; "ASCII" -> "ASCII"; "Any" -> "IsAssigned"
                "Uppercase" -> "IsUppercase"; "Lowercase" -> "IsLowercase"; "Ideographic" -> "IsIdeographic"
                else -> v
            }
        }
    }

    private fun charClass(src: String, i0: Int, out: StringBuilder, unicode: Boolean): Int {
        var i = i0 + 1
        var negate = false
        if (i < src.length && src[i] == '^') { negate = true; i++ }
        if (i < src.length && src[i] == ']') {
            // [] matches nothing, [^] matches anything
            out.append(if (negate) "[\\s\\S]" else "(?!)")
            return i + 1
        }
        out.append('[')
        if (negate) out.append('^')
        val start = out.length
        while (i < src.length && src[i] != ']') {
            val c = src[i]
            when {
                c == '\\' -> {
                    if (i + 1 < src.length && src[i + 1] == 'S') { out.append("[^$WS]"); i += 2; continue }
                    if (i + 1 < src.length && (src[i + 1] == 'D' || src[i + 1] == 'W')) { out.append("\\").append(src[i + 1]); i += 2; continue }
                    i = escape(src, i, out, unicode, true, emptyMap(), 0)
                }
                c == '[' -> { out.append("\\["); i++ }
                c == '&' && i + 1 < src.length && src[i + 1] == '&' -> { out.append("\\&\\&"); i += 2 }
                c == '^' && out.length == start -> { out.append("\\^"); i++ }
                c == '-' && (out.length == start || (i + 1 < src.length && src[i + 1] == ']')) -> { out.append("\\-"); i++ }
                else -> { val cp = src.codePointAt(i); if (cp > 127) appendCpRaw(out, cp) else out.appendCodePoint(cp); i += Character.charCount(cp) }
            }
        }
        out.append(']')
        return i + 1
    }
    private fun appendCpRaw(out: StringBuilder, cp: Int) { out.append("\\x{").append(Integer.toHexString(cp)).append('}') }
}

/** Lets a backtracking match be interrupted: java.util.regex only reads its input through charAt, so poll the realm there. */
private class InterruptibleChars(private val s: String, private val r: Realm) : CharSequence {
    private var n = 0
    override val length get() = s.length
    override fun get(index: Int): Char { if ((++n and 0x3FFF) == 0) r.checkInterrupt(); return s[index] }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = s.substring(startIndex, endIndex)
    override fun toString() = s
}

object RegExpBuiltins {
    /** V8's wording for what java.util.regex complained about ("Unclosed group near index 1" -> "Unterminated group"). */
    private fun v8Reason(j: String): String = when {
        j.startsWith("Unclosed character class") -> "Unterminated character class"
        j.startsWith("Unclosed group") -> "Unterminated group"
        j.startsWith("Dangling meta character") -> "Nothing to repeat"
        j.startsWith("Illegal character range") -> "Range out of order in character class"
        j.startsWith("Unmatched closing ')'") -> "Unmatched ')'"
        j.startsWith("Illegal repetition range") -> "numbers out of order in {} quantifier"
        j.startsWith("Unknown character property") || j.startsWith("Unknown Unicode property") || j.startsWith("Unknown character script") -> "Invalid property name"
        j.startsWith("Hexadecimal codepoint is too big") -> "Invalid Unicode escape"
        j.startsWith("Named capturing group") && j.contains("already defined") -> "Duplicate capture group name"
        j.startsWith("named capturing group is missing trailing") -> "Invalid capture group name"
        j.startsWith("Look-behind group does not have an obvious maximum length") -> "Invalid regular expression"
        else -> j.substringBefore(" near index").ifEmpty { "Invalid regular expression" }
    }
    private val cache = object : LinkedHashMap<String, Pair<Pattern, List<String?>>>(256, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Pattern, List<String?>>>?) = size > 512 }

    fun compile(r: Realm, source: String, flags: String): Pair<Pattern, List<String?>> {
        for (f in flags) if (f !in "dgimsuyv" || flags.count { it == f } > 1) throw r.syntaxError("Invalid flags supplied to RegExp constructor '$flags'")
        val key = "$flags/$source"
        synchronized(cache) { cache[key]?.let { return it } }
        fun bad(why: String): Nothing = throw r.syntaxError("Invalid regular expression: /$source/${flags.filter { it == 'u' || it == 'v' }}: $why")
        if (source.takeLastWhile { it == '\\' }.length % 2 == 1) bad("\\ at end of pattern")
        Regex("\\(\\?<([^>]*)>").findAll(source).forEach { m -> val nm = m.groupValues[1]; if (!m.value.startsWith("(?<=") && !m.value.startsWith("(?<!") && !Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*").matches(nm)) bad("Invalid capture group name") }
        val t = RegexTranslator.translate(source, flags)
        val p = try { Pattern.compile(t.pattern, t.flags) } catch (e: Exception) { bad(v8Reason(e.message?.lineSequence()?.firstOrNull() ?: "")) }
        val res = p to t.groupNames
        synchronized(cache) { cache[key] = res }
        return res
    }

    fun install(r: Realm) = with(r) {
        val P = regexpProto
        fun create(src: String, flags: String, proto: JSObject = regexpProto): JSRegExp {
            val (p, names) = compile(r, src, flags)
            val re = JSRegExp(proto, src, flags, p, names)
            re.defineData("lastIndex", 0.0, PW)
            return re
        }
        regexpFactory = { s, f -> create(s, f) }
        lateinit var R: NativeFunction
        R = ctor("RegExp", 2, P) { _, a, nt ->
            val pat = a.arg(0); val fl = a.arg(1)
            if (nt == null && pat is JSRegExp && fl === Undefined && pat.get("constructor", pat) === R) return@ctor pat
            val src: String; val flags: String
            if (pat is JSRegExp) { src = pat.source; flags = if (fl === Undefined) pat.flags else JS.toString(fl) }
            else { src = if (pat === Undefined) "(?:)" else JS.toString(pat); flags = if (fl === Undefined) "" else JS.toString(fl) }
            create(src.ifEmpty { "(?:)" }, flags, if (nt != null) protoFromCtor(nt, regexpProto) else regexpProto)
        }
        R.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        fun re(t: Any?): JSRegExp = t as? JSRegExp ?: throw typeError("RegExp method called on incompatible receiver ${objectLabel(t)}")
        for ((n, ch) in listOf("global" to 'g', "ignoreCase" to 'i', "multiline" to 'm', "dotAll" to 's', "unicode" to 'u', "sticky" to 'y', "hasIndices" to 'd', "unicodeSets" to 'v'))
            getter(P, n) { t, _, _ -> if (t === regexpProto) Undefined else ch in re(t).flags }
        getter(P, "source") { t, _, _ -> if (t === regexpProto) "(?:)" else re(t).source.replace("/", "\\/").replace("\n", "\\n") }
        getter(P, "flags") { t, _, _ -> val o = t as? JSObject ?: throw typeError("flags getter on non-object"); val sb = StringBuilder(); for ((n, ch) in listOf("hasIndices" to 'd', "global" to 'g', "ignoreCase" to 'i', "multiline" to 'm', "dotAll" to 's', "unicode" to 'u', "unicodeSets" to 'v', "sticky" to 'y')) if (JS.toBoolean(o.get(n, o))) sb.append(ch); sb.toString() }
        method(P, "compile", 2) { t, a, _ -> t }
        method(P, "exec", 1) { t, a, _ -> exec(r, re(t), JS.toString(a.arg(0))) }
        method(P, "test", 1) { t, a, _ -> val o = t as? JSObject ?: throw typeError("RegExp.prototype.test called on incompatible receiver"); regExpExec(r, o, JS.toString(a.arg(0))) !== JSNull }
        method(P, "toString", 0) { t, _, _ -> val o = t as? JSObject ?: throw typeError("RegExp.prototype.toString called on incompatible receiver"); "/" + JS.toString(o.get("source", o)) + "/" + JS.toString(o.get("flags", o)) }
        method(P, symMatch, "[Symbol.match]", 1) { t, a, _ ->
            val rx = t as JSObject; val s = JS.toString(a.arg(0))
            val flags = JS.toString(rx.get("flags", rx))
            if ('g' !in flags) return@method regExpExec(r, rx, s)
            rx.put("lastIndex", 0.0)
            val out = ArrayList<Any?>()
            while (true) {
                val m = regExpExec(r, rx, s)
                if (m === JSNull) break
                val ms = JS.toString((m as JSObject).get("0", m))
                out.add(ms)
                if (ms.isEmpty()) { val li = JS.toLength(rx.get("lastIndex", rx)); rx.put("lastIndex", advance(s, li, 'u' in flags).toDouble()) }
            }
            if (out.isEmpty()) JSNull else newArray(out)
        }
        method(P, symMatchAll, "[Symbol.matchAll]", 1) { t, a, _ ->
            val rx = t as JSObject; val s = JS.toString(a.arg(0))
            val flags = JS.toString(rx.get("flags", rx))
            val clone = create((rx as? JSRegExp)?.source ?: JS.toString(rx.get("source", rx)), flags)
            clone.put("lastIndex", JS.toLength(rx.get("lastIndex", rx)).toDouble())
            val global = 'g' in flags; val uni = 'u' in flags
            var done = false
            val it = JSObject(regexpStringIterProto)
            it.host = {
                if (done) iterResult(Undefined, true)
                else {
                    val m = regExpExec(r, clone, s)
                    if (m === JSNull) { done = true; iterResult(Undefined, true) }
                    else {
                        if (!global) done = true
                        else if (JS.toString((m as JSObject).get("0", m)).isEmpty()) { val li = JS.toLength(clone.get("lastIndex", clone)); clone.put("lastIndex", advance(s, li, uni).toDouble()) }
                        iterResult(m, false)
                    }
                }
            }
            it
        }
        method(regexpStringIterProto, "next", 0) { t, _, _ -> @Suppress("UNCHECKED_CAST") ((t as JSObject).host as () -> Any?)() }
        regexpStringIterProto.defineData(symToStringTag, "RegExp String Iterator", PC)
        method(P, symSearch, "[Symbol.search]", 1) { t, a, _ ->
            val rx = t as JSObject; val s = JS.toString(a.arg(0))
            val prev = rx.get("lastIndex", rx)
            rx.put("lastIndex", 0.0)
            val m = regExpExec(r, rx, s)
            rx.put("lastIndex", prev)
            if (m === JSNull) -1.0 else (m as JSObject).get("index", m)
        }
        method(P, symSplit, "[Symbol.split]", 2) { t, a, _ ->
            val rx = re(t); val s = JS.toString(a.arg(0))
            val lim = if (a.arg(1) === Undefined) Long.MAX_VALUE else JS.toUint32(a.arg(1))
            val out = ArrayList<Any?>()
            if (lim == 0L) return@method newArray()
            if (s.isEmpty()) { return@method if (exec(r, create(rx.source, rx.flags.replace("g", "") + "y"), s) === JSNull) newArray(listOf(s)) else newArray() }
            val m = rx.pattern.matcher(InterruptibleChars(s, r))
            var p = 0; var q = 0
            while (q < s.length) {
                m.region(q, s.length); m.useTransparentBounds(true); m.useAnchoringBounds(false)
                if (!m.lookingAt()) { q = advance(s, q.toLong(), rx.unicode).toInt(); continue }
                val e = m.end()
                if (e == p || (e == q && m.start() == e && e == s.length)) { q = advance(s, q.toLong(), rx.unicode).toInt(); continue }
                if (m.end() == m.start() && m.start() == p) { q = advance(s, q.toLong(), rx.unicode).toInt(); continue }
                out.add(s.substring(p, q)); if (out.size.toLong() == lim) return@method newArray(out)
                for (g in 1..m.groupCount()) { out.add(m.group(g) ?: Undefined); if (out.size.toLong() == lim) return@method newArray(out) }
                p = e; q = if (e == q) advance(s, q.toLong(), rx.unicode).toInt() else e
            }
            out.add(s.substring(p))
            newArray(out)
        }
        method(P, symReplace, "[Symbol.replace]", 2) { t, a, _ ->
            val rx = t as JSObject; val s = JS.toString(a.arg(0)); val rep = a.arg(1)
            val fnRep = JS.isCallable(rep); val repStr = if (fnRep) "" else JS.toString(rep)
            val flags = JS.toString(rx.get("flags", rx))
            val global = 'g' in flags
            if (global) rx.put("lastIndex", 0.0)
            val results = ArrayList<JSObject>()
            while (true) {
                val m = regExpExec(r, rx, s)
                if (m === JSNull) break
                results.add(m as JSObject)
                if (!global) break
                if (JS.toString(m.get("0", m)).isEmpty()) { val li = JS.toLength(rx.get("lastIndex", rx)); rx.put("lastIndex", advance(s, li, 'u' in flags).toDouble()) }
            }
            val sb = StringBuilder(); var next = 0
            for (m in results) {
                val matched = JS.toString(m.get("0", m))
                val pos = JS.toIntegerOrInfinity(m.get("index", m)).toInt().coerceIn(0, s.length)
                val n = maxOf(0, JS.toLength(m.get("length", m)).toInt() - 1)
                val caps = (1..n).map { val c = m.get(it.toString(), m); if (c === Undefined) Undefined else JS.toString(c) }
                val groups = m.get("groups", m)
                val replacement = if (fnRep) {
                    val args = ArrayList<Any?>(); args.add(matched); args.addAll(caps); args.add(pos.toDouble()); args.add(s); if (groups !== Undefined) args.add(groups)
                    JS.toString(call(rep, Undefined, args.toTypedArray()))
                } else StringBuiltins.substitution(matched, s, pos, caps, if (groups === Undefined) null else JS.toObject(groups), repStr)
                if (pos >= next) { sb.append(s, next, pos).append(replacement); next = pos + matched.length }
            }
            if (next < s.length) sb.append(s, next, s.length)
            sb.toString()
        }

    }

    private val Realm.regexpStringIterProto: JSObject get() = slots.getOrPut("regexpStringIterProto") { JSObject(iteratorProto) } as JSObject

    fun advance(s: String, i: Long, unicode: Boolean): Long {
        if (!unicode || i + 1 >= s.length) return i + 1
        return if (Character.isHighSurrogate(s[i.toInt()]) && Character.isLowSurrogate(s[i.toInt() + 1])) i + 2 else i + 1
    }

    /** RegExpExec abstract op (honors overridden exec). */
    fun regExpExec(r: Realm, rx: JSObject, s: String): Any? {
        val exec = rx.get("exec", rx)
        if (JS.isCallable(exec) && exec !== r.regexpProto.getOwnData("exec")) {
            val res = r.call(exec, rx, arrayOf(s))
            if (res !is JSObject && res !== JSNull) throw r.typeError("exec result must be an object or null")
            return res
        }
        if (rx !is JSRegExp) throw r.typeError("RegExp exec method called on incompatible receiver")
        return exec(r, rx, s)
    }

    fun exec(r: Realm, rx: JSRegExp, s: String): Any? {
        val globalOrSticky = rx.global || rx.sticky
        var last = if (globalOrSticky) JS.toLength(rx.get("lastIndex", rx)) else 0L
        if (last > s.length) { if (globalOrSticky) rx.put("lastIndex", 0.0); return JSNull }
        val m = rx.pattern.matcher(InterruptibleChars(s, r))
        m.useTransparentBounds(true); m.useAnchoringBounds(false)
        val found: Boolean
        if (rx.sticky) { m.region(last.toInt(), s.length); found = m.lookingAt() }
        else found = m.find(last.toInt())
        if (!found) { if (globalOrSticky) rx.put("lastIndex", 0.0); return JSNull }
        if (globalOrSticky) rx.put("lastIndex", m.end().toDouble())
        return matchResult(r, rx, m, s)
    }

    private fun matchResult(r: Realm, rx: JSRegExp, m: Matcher, s: String): JSArray {
        val arr = r.newArray()
        arr.dense.add(m.group())
        for (g in 1..m.groupCount()) arr.dense.add(m.group(g) ?: Undefined)
        arr.defineData("index", m.start().toDouble(), PWEC)
        arr.defineData("input", s, PWEC)
        val names = rx.groupNames
        if (names.any { it != null }) {
            val groups = JSObject(null)
            names.forEachIndexed { i, n -> if (n != null) groups.defineData(n, if (i + 1 <= m.groupCount()) m.group(i + 1) ?: Undefined else Undefined, PWEC) }
            arr.defineData("groups", groups, PWEC)
        } else arr.defineData("groups", Undefined, PWEC)
        if (rx.hasIndices) {
            val ind = r.newArray()
            for (g in 0..m.groupCount()) ind.dense.add(if (m.start(g) < 0) Undefined else r.newArray(listOf(m.start(g).toDouble(), m.end(g).toDouble())))
            arr.defineData("indices", ind, PWEC)
        }
        return arr
    }
}

private val QUANT = Regex("^\\{(\\d+)(,(\\d*))?\\}")
