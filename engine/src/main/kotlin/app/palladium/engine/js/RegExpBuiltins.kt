package app.palladium.engine.js

class JSRegExp(proto: JSObject?, var source: String, var flags: String, var regex: JsRegex) : JSObject(proto) {
    val groupNames: List<String?> get() = regex.names
    override val className get() = "RegExp"
    val global get() = 'g' in flags
    val sticky get() = 'y' in flags
    val unicode get() = 'u' in flags || 'v' in flags
    val hasIndices get() = 'd' in flags
}

object RegExpBuiltins {
    private val cache = object : LinkedHashMap<String, JsRegex>(256, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, JsRegex>?) = size > 512 }

    /** EscapeRegExpPattern: a `/` outside a class and line terminators are escaped so that `/source/flags` reads back as the same regexp. */
    fun escapeSource(src: String): String {
        if (src.none { it == '/' || it == '\n' || it == '\r' || it == '\u2028' || it == '\u2029' }) return src
        val sb = StringBuilder(); var inClass = false; var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c == '\\' && i + 1 < src.length -> { val n = src[i + 1]; if (n == '\n') sb.append("\\n") else if (n == '\r') sb.append("\\r") else if (n == '\u2028') sb.append("\\u2028") else if (n == '\u2029') sb.append("\\u2029") else sb.append(c).append(n); i += 2; continue }
                c == '[' -> { inClass = true; sb.append(c) }
                c == ']' -> { inClass = false; sb.append(c) }
                c == '/' && !inClass -> sb.append("\\/")
                c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\u2028' -> sb.append("\\u2028"); c == '\u2029' -> sb.append("\\u2029")
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    fun compile(r: Realm, source: String, flags: String): JsRegex {
        for (f in flags) if (f !in "dgimsuyv" || flags.count { it == f } > 1) throw r.syntaxError("Invalid flags supplied to RegExp constructor '$flags'")
        if ('u' in flags && 'v' in flags) throw r.syntaxError("Invalid flags supplied to RegExp constructor '$flags'")
        val key = "$flags/$source"
        synchronized(cache) { cache[key]?.let { return it } }
        val re = try { RegexEngine.compile(source, flags) } catch (e: RegexSyntaxError) { throw r.syntaxError("Invalid regular expression: /$source/$flags: ${e.message}") }
        synchronized(cache) { cache[key] = re }
        return re
    }

    fun install(r: Realm) = with(r) {
        val P = regexpProto
        fun create(src: String, flags: String, proto: JSObject = regexpProto): JSRegExp {
            val re = JSRegExp(proto, src, flags, compile(r, src, flags))
            re.defineData("lastIndex", 0.0, PW)
            return re
        }
        regexpFactory = { s, f -> create(s, f) }
        lateinit var R: NativeFunction
        fun isRegExp(v: Any?): Boolean { if (v !is JSObject) return false; val m = v.get(symMatch, v); return if (m !== Undefined) JS.toBoolean(m) else v is JSRegExp }
        R = ctor("RegExp", 2, P) { _, a, nt ->
            val pat = a.arg(0); val fl = a.arg(1)
            val patIsRegExp = isRegExp(pat)
            var newTarget: JSObject? = nt
            if (nt == null) {
                newTarget = R
                if (patIsRegExp && fl === Undefined) { val pc = (pat as JSObject).get("constructor", pat); if (pc === R) return@ctor pat }
            }
            val src: Any?; val flg: Any?
            if (pat is JSRegExp) { src = pat.source; flg = if (fl === Undefined) pat.flags else fl }
            else if (patIsRegExp) { val po = pat as JSObject; src = po.get("source", po); flg = if (fl === Undefined) po.get("flags", po) else fl }
            else { src = pat; flg = fl }
            val proto = protoFromCtor(newTarget!!, regexpProto)
            val ss = if (src === Undefined) "" else JS.toString(src); val ff = if (flg === Undefined) "" else JS.toString(flg)
            create(ss.ifEmpty { "(?:)" }, ff, proto)
        }
        method(R, "escape", 1) { _, a, _ ->
            val str = a.arg(0) as? String ?: throw typeError("RegExp.escape requires a string")
            val sb = StringBuilder(); var i = 0
            while (i < str.length) {
                val cp = str.codePointAt(i); val n = Character.charCount(cp)
                val c = cp
                if (i == 0 && (c in '0'.code..'9'.code || c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code)) sb.append("\\x").append(String.format("%02x", c))
                else if (c < 128 && "^$\\.*+?()[]{}|/".indexOf(c.toChar()) >= 0) sb.append('\\').appendCodePoint(c)
                else if (c == 9) sb.append("\\t") else if (c == 10) sb.append("\\n") else if (c == 11) sb.append("\\v") else if (c == 12) sb.append("\\f") else if (c == 13) sb.append("\\r")
                else if (c < 128 && ",-=<>#&!%:;@~'`\"".indexOf(c.toChar()) >= 0 || c == 0x20 || c == 0xA0 || c == 0x1680 || c in 0x2000..0x200A || c == 0x202F || c == 0x205F || c == 0x3000 || c == 0xFEFF || c == 0x2028 || c == 0x2029 || (c in 0xD800..0xDFFF)) {
                    if (c <= 0xFF) sb.append("\\x").append(String.format("%02x", c)) else sb.append("\\u").append(String.format("%04x", c))
                } else sb.appendCodePoint(c)
                i += n
            }
            sb.toString()
        }
        R.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        fun setLI(o: JSObject, v: Double) { if (!o.set("lastIndex", v, o)) throw typeError("Cannot assign to read only property 'lastIndex' of object '[object RegExp]'") }
        fun re(t: Any?): JSRegExp = t as? JSRegExp ?: throw typeError("RegExp method called on incompatible receiver ${objectLabel(t)}")
        for ((n, ch) in listOf("global" to 'g', "ignoreCase" to 'i', "multiline" to 'm', "dotAll" to 's', "unicode" to 'u', "sticky" to 'y', "hasIndices" to 'd', "unicodeSets" to 'v'))
            getter(P, n) { t, _, _ -> if (t === regexpProto) Undefined else ch in re(t).flags }
        getter(P, "source") { t, _, _ -> if (t === regexpProto) "(?:)" else escapeSource(re(t).source) }
        getter(P, "flags") { t, _, _ -> val o = t as? JSObject ?: throw typeError("flags getter on non-object"); val sb = StringBuilder(); for ((n, ch) in listOf("hasIndices" to 'd', "global" to 'g', "ignoreCase" to 'i', "multiline" to 'm', "dotAll" to 's', "unicode" to 'u', "unicodeSets" to 'v', "sticky" to 'y')) if (JS.toBoolean(o.get(n, o))) sb.append(ch); sb.toString() }
        method(P, "compile", 2) { t, a, _ ->
            val o = t as? JSRegExp ?: throw typeError("RegExp.prototype.compile called on incompatible receiver ${JS.toStringSafe(t)}")
            val pat = a.arg(0); val fl = a.arg(1)
            val src: String; val flg: String
            if (pat is JSRegExp) { if (fl !== Undefined) throw typeError("Cannot supply flags when constructing one RegExp from another"); src = pat.source; flg = pat.flags }
            else { src = if (pat === Undefined) "" else JS.toString(pat); flg = if (fl === Undefined) "" else JS.toString(fl) }
            val rc = compile(r, src.ifEmpty { "(?:)" }, flg)
            o.source = src.ifEmpty { "(?:)" }; o.flags = flg; o.regex = rc
            if (!o.set("lastIndex", 0.0, o)) throw typeError("Cannot assign to read only property 'lastIndex' of object '[object RegExp]'")
            o
        }
        val execFn = method(P, "exec", 1) { t, a, _ -> exec(r, re(t), JS.toString(a.arg(0))) }
        method(P, "test", 1) { t, a, _ -> val o = t as? JSObject ?: throw typeError("RegExp.prototype.test called on incompatible receiver"); regExpExec(r, o, JS.toString(a.arg(0))) !== JSNull }
        method(P, "toString", 0) { t, _, _ -> val o = t as? JSObject ?: throw typeError("RegExp.prototype.toString called on incompatible receiver"); "/" + JS.toString(o.get("source", o)) + "/" + JS.toString(o.get("flags", o)) }
        method(P, symMatch, "[Symbol.match]", 1) { t, a, _ ->
            val rx = t as? JSObject ?: throw typeError("RegExp method called on incompatible receiver ${JS.toStringSafe(t)}"); val s = JS.toString(a.arg(0))
            val flags = JS.toString(rx.get("flags", rx))
            if ('g' !in flags) return@method regExpExec(r, rx, s)
            setLI(rx, 0.0)
            val out = ArrayList<Any?>()
            while (true) {
                val m = regExpExec(r, rx, s)
                if (m === JSNull) break
                val ms = JS.toString((m as JSObject).get("0", m))
                out.add(ms)
                if (ms.isEmpty()) { val li = JS.toLength(rx.get("lastIndex", rx)); setLI(rx, advance(s, li, 'u' in flags || 'v' in flags).toDouble()) }
            }
            if (out.isEmpty()) JSNull else newArray(out)
        }
        method(P, symMatchAll, "[Symbol.matchAll]", 1) { t, a, _ ->
            val rx = t as? JSObject ?: throw typeError("RegExp method called on incompatible receiver ${JS.toStringSafe(t)}"); val s = JS.toString(a.arg(0))
            val flags = JS.toString(rx.get("flags", rx))
            val C = promiseOps.speciesConstructor(rx, R)
            val clone = construct(C, arrayOf(rx, flags)) as JSObject
            setLI(clone, JS.toLength(rx.get("lastIndex", rx)).toDouble())
            val global = 'g' in flags; val uni = 'u' in flags || 'v' in flags
            var done = false
            val it = JSObject(regexpStringIterProto)
            it.host = {
                if (done) iterResult(Undefined, true)
                else {
                    val m = regExpExec(r, clone, s)
                    if (m === JSNull) { done = true; iterResult(Undefined, true) }
                    else {
                        if (!global) done = true
                        else if (JS.toString((m as JSObject).get("0", m)).isEmpty()) { val li = JS.toLength(clone.get("lastIndex", clone)); setLI(clone, advance(s, li, uni).toDouble()) }
                        iterResult(m, false)
                    }
                }
            }
            it
        }
        method(regexpStringIterProto, "next", 0) { t, _, _ -> @Suppress("UNCHECKED_CAST") ((t as? JSObject)?.host as? (() -> Any?) ?: throw typeError("next method called on incompatible receiver ${JS.toStringSafe(t)}"))() }
        regexpStringIterProto.defineData(symToStringTag, "RegExp String Iterator", PC)
        method(P, symSearch, "[Symbol.search]", 1) { t, a, _ ->
            val rx = t as? JSObject ?: throw typeError("RegExp method called on incompatible receiver ${JS.toStringSafe(t)}"); val s = JS.toString(a.arg(0))
            val prev = rx.get("lastIndex", rx)
            if (!JS.sameValue(prev, 0.0)) setLI(rx, 0.0)
            val m = regExpExec(r, rx, s)
            val cur = rx.get("lastIndex", rx)
            if (!JS.sameValue(cur, prev)) { if (!rx.set("lastIndex", prev, rx)) throw typeError("Cannot assign to read only property 'lastIndex'") }
            if (m === JSNull) -1.0 else (m as JSObject).get("index", m)
        }
        method(P, symSplit, "[Symbol.split]", 2) { t, a, _ ->
            val rx = t as? JSObject ?: throw typeError("RegExp method called on incompatible receiver ${JS.toStringSafe(t)}"); val s = JS.toString(a.arg(0))
            val C = promiseOps.speciesConstructor(rx, R)
            val flags = JS.toString(rx.get("flags", rx))
            val uni = 'u' in flags || 'v' in flags
            val newFlags = if ('y' in flags) flags else flags + "y"
            val splitter = construct(C, arrayOf(rx, newFlags)) as JSObject
            val out = ArrayList<Any?>()
            val lim = if (a.arg(1) === Undefined) 4294967295L else JS.toUint32(a.arg(1))
            if (lim == 0L) return@method newArray()
            if (s.isEmpty()) { return@method if (regExpExec(r, splitter, s) !== JSNull) newArray() else newArray(listOf(s)) }
            val size = s.length
            var p = 0; var q = 0
            val fast = splitter is JSRegExp && splitter.proto === regexpProto && splitter.getOwnProperty("exec") == null && regexpProto.getOwnData("exec") === execFn
            while (q < size) {
                if (fast) {
                    val sp = splitter as JSRegExp
                    val m = sp.regex.exec(s, q, true) { r.checkInterrupt() }
                    if (m == null) { q = advance(s, q.toLong(), uni).toInt(); continue }
                    val e = minOf(m.end(), size)
                    if (e == p) { q = advance(s, q.toLong(), uni).toInt(); continue }
                    out.add(s.substring(p, q)); if (out.size.toLong() == lim) return@method newArray(out)
                    p = e
                    for (g in 1..sp.regex.groupCount) { out.add(m.group(s, g) ?: Undefined); if (out.size.toLong() == lim) return@method newArray(out) }
                    q = p
                    continue
                }
                setLI(splitter, q.toDouble())
                val z = regExpExec(r, splitter, s)
                if (z === JSNull) { q = advance(s, q.toLong(), uni).toInt(); continue }
                val e = minOf(JS.toLength(splitter.get("lastIndex", splitter)), size.toLong()).toInt()
                if (e == p) { q = advance(s, q.toLong(), uni).toInt(); continue }
                out.add(s.substring(p, q)); if (out.size.toLong() == lim) return@method newArray(out)
                p = e
                val zo = z as JSObject
                val ncap = maxOf(JS.toLength(zo.get("length", zo)) - 1, 0L)
                for (i in 1..ncap) { out.add(zo.get(i.toString(), zo)); if (out.size.toLong() == lim) return@method newArray(out) }
                q = p
            }
            out.add(s.substring(p))
            newArray(out)
        }
        method(P, symReplace, "[Symbol.replace]", 2) { t, a, _ ->
            val rx = t as? JSObject ?: throw typeError("RegExp method called on incompatible receiver ${JS.toStringSafe(t)}"); val s = JS.toString(a.arg(0)); val rep = a.arg(1)
            val fnRep = JS.isCallable(rep); val repStr = if (fnRep) "" else JS.toString(rep)
            val flags = JS.toString(rx.get("flags", rx))
            val global = 'g' in flags
            if (global) setLI(rx, 0.0)
            val results = ArrayList<JSObject>()
            while (true) {
                val m = regExpExec(r, rx, s)
                if (m === JSNull) break
                results.add(m as JSObject)
                if (!global) break
                if (JS.toString(m.get("0", m)).isEmpty()) { val li = JS.toLength(rx.get("lastIndex", rx)); setLI(rx, advance(s, li, 'u' in flags || 'v' in flags).toDouble()) }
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
        var last = JS.toLength(rx.get("lastIndex", rx))
        if (!globalOrSticky) last = 0L
        fun setLast(v: Double) { if (!rx.set("lastIndex", v, rx)) throw r.typeError("Cannot assign to read only property 'lastIndex' of object '[object RegExp]'") }
        if (last > s.length) { if (globalOrSticky) setLast(0.0); return JSNull }
        val m = rx.regex.exec(s, last.toInt(), rx.sticky) { r.checkInterrupt() }
        if (m == null) { if (globalOrSticky) setLast(0.0); return JSNull }
        if (globalOrSticky) setLast(m.end().toDouble())
        return matchResult(r, rx, m, s)
    }

    private fun matchResult(r: Realm, rx: JSRegExp, m: JsRegex.Match, s: String): JSArray {
        val re = rx.regex
        val arr = r.newArray()
        arr.dense.add(m.group(s))
        for (g in 1..re.groupCount) arr.dense.add(m.group(s, g) ?: Undefined)
        arr.defineData("index", m.start().toDouble(), PWEC)
        arr.defineData("input", s, PWEC)
        val ng = re.nameGroups
        if (ng.isNotEmpty()) {
            val groups = JSObject(null)
            for ((n, idxs) in ng) groups.defineData(n, idxs.firstNotNullOfOrNull { m.group(s, it) } ?: Undefined, PWEC)
            arr.defineData("groups", groups, PWEC)
        } else arr.defineData("groups", Undefined, PWEC)
        if (rx.hasIndices) {
            val ind = r.newArray()
            fun pair(g: Int): Any? = if (m.start(g) < 0) Undefined else r.newArray(listOf(m.start(g).toDouble(), m.end(g).toDouble()))
            for (g in 0..re.groupCount) ind.dense.add(pair(g))
            if (ng.isNotEmpty()) { val ig = JSObject(null); for ((n, idxs) in ng) ig.defineData(n, idxs.firstOrNull { m.start(it) >= 0 }?.let { pair(it) } ?: Undefined, PWEC); ind.defineData("groups", ig, PWEC) } else ind.defineData("groups", Undefined, PWEC)
            arr.defineData("indices", ind, PWEC)
        }
        return arr
    }
}

