package app.palladium.engine.js

import java.text.Normalizer

class JSStringIterator(proto: JSObject?, val s: String) : JSObject(proto) { var i = 0 }

object StringBuiltins {
    fun install(r: Realm) = with(r) {
        val P = stringProto
        val S = ctor("String", 1, P) { _, a, nt ->
            val s = if (a.isEmpty()) "" else { val v = a[0]; if (nt == null && v is JSSymbol) v.toString() else JS.toString(v) }
            if (nt != null) JSBoxed(protoFromCtor(nt, stringProto), s) else s
        }
        method(S, "fromCharCode", 1) { _, a, _ -> val sb = StringBuilder(a.size); for (v in a) sb.append(JS.toUint16(v).toChar()); sb.toString() }
        method(S, "fromCodePoint", 1) { _, a, _ -> val sb = StringBuilder(); for (v in a) { val d = JS.toNumber(v); if (d != Math.floor(d) || d < 0 || d > 0x10FFFF) throw rangeError("Invalid code point ${JS.toStringSafe(v)}"); sb.appendCodePoint(d.toInt()) }; sb.toString() }
        method(S, "raw", 1) { _, a, _ ->
            val cooked = JS.toObject(a.arg(0)); val raw = JS.toObject(cooked.get("raw", cooked)); val len = lengthOf(raw)
            val sb = StringBuilder()
            for (i in 0 until len) { sb.append(JS.toString(raw.get(i.toString(), raw))); if (i + 1 < len && i + 1 < a.size) sb.append(JS.toString(a[(i + 1).toInt()])) }
            sb.toString()
        }
        fun str(t: Any?, m: String): String = when (t) {
            is String -> t
            is JSBoxed -> if (t.value is String) t.value else JS.toString(t)
            Undefined, JSNull, null -> throw typeError("String.prototype.$m called on null or undefined")
            else -> JS.toString(t)
        }
        method(P, "toString", 0) { t, _, _ -> t as? String ?: ((t as? JSBoxed)?.value as? String) ?: throw typeError("String.prototype.toString requires that 'this' be a String") }
        method(P, "valueOf", 0) { t, _, _ -> t as? String ?: ((t as? JSBoxed)?.value as? String) ?: throw typeError("String.prototype.valueOf requires that 'this' be a String") }
        method(P, "charAt", 1) { t, a, _ -> val s = str(t, "charAt"); val i = JS.toIntegerOrInfinity(a.arg(0)); if (i < 0 || i >= s.length) "" else s[i.toInt()].toString() }
        method(P, "charCodeAt", 1) { t, a, _ -> val s = str(t, "charCodeAt"); val i = JS.toIntegerOrInfinity(a.arg(0)); if (i < 0 || i >= s.length) Double.NaN else s[i.toInt()].code.toDouble() }
        method(P, "codePointAt", 1) { t, a, _ -> val s = str(t, "codePointAt"); val i = JS.toIntegerOrInfinity(a.arg(0)); if (i < 0 || i >= s.length) Undefined else s.codePointAt(i.toInt()).toDouble() }
        method(P, "at", 1) { t, a, _ -> val s = str(t, "at"); val k0 = JS.toIntegerOrInfinity(a.arg(0)); val k = if (k0 >= 0) k0 else s.length + k0; if (k < 0 || k >= s.length) Undefined else s[k.toInt()].toString() }
        method(P, "indexOf", 1) { t, a, _ -> val s = str(t, "indexOf"); val sub = JS.toString(a.arg(0)); val pos = JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, s.length.toDouble()).toInt(); s.indexOf(sub, pos).toDouble() }
        method(P, "lastIndexOf", 1) { t, a, _ -> val s = str(t, "lastIndexOf"); val sub = JS.toString(a.arg(0)); val n = JS.toNumber(a.arg(1)); val pos = if (n.isNaN()) s.length else JS.toIntegerOrInfinity(n).coerceIn(0.0, s.length.toDouble()).toInt(); s.lastIndexOf(sub, pos).toDouble() }
        fun noRegex(v: Any?, m: String) { if (v is JSObject) { val mm = v.get(symMatch, v); if (if (mm !== Undefined) JS.toBoolean(mm) else v is JSRegExp) throw typeError("First argument to String.prototype.$m must not be a regular expression") } }
        method(P, "includes", 1) { t, a, _ -> val s = str(t, "includes"); noRegex(a.arg(0), "includes"); val sub = JS.toString(a.arg(0)); val pos = JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, s.length.toDouble()).toInt(); s.indexOf(sub, pos) >= 0 }
        method(P, "startsWith", 1) { t, a, _ -> val s = str(t, "startsWith"); noRegex(a.arg(0), "startsWith"); val sub = JS.toString(a.arg(0)); val pos = JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, s.length.toDouble()).toInt(); s.startsWith(sub, pos) }
        method(P, "endsWith", 1) { t, a, _ -> val s = str(t, "endsWith"); noRegex(a.arg(0), "endsWith"); val sub = JS.toString(a.arg(0)); val end = if (a.arg(1) === Undefined) s.length else JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, s.length.toDouble()).toInt(); val st = end - sub.length; st >= 0 && s.startsWith(sub, st) }
        method(P, "slice", 2) { t, a, _ -> val s = str(t, "slice"); val len = s.length; fun rel(v: Any?, d: Int): Int { if (v === Undefined) return d; val x = JS.toIntegerOrInfinity(v); return if (x < 0) maxOf(0.0, len + x).toInt() else minOf(x, len.toDouble()).toInt() }; val st = rel(a.arg(0), 0); val e = rel(a.arg(1), len); if (st >= e) "" else s.substring(st, e) }
        method(P, "substring", 2) { t, a, _ -> val s = str(t, "substring"); val len = s.length; val st = JS.toIntegerOrInfinity(a.arg(0)).coerceIn(0.0, len.toDouble()).toInt(); val e = if (a.arg(1) === Undefined) len else JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, len.toDouble()).toInt(); s.substring(minOf(st, e), maxOf(st, e)) }
        method(P, "substr", 2) { t, a, _ -> val s = str(t, "substr"); val len = s.length; var st = JS.toIntegerOrInfinity(a.arg(0)); if (st < 0) st = maxOf(0.0, len + st); st = minOf(st, len.toDouble()); val l = if (a.arg(1) === Undefined) len.toDouble() else JS.toIntegerOrInfinity(a.arg(1)).coerceIn(0.0, len.toDouble()); val e = minOf(st + l, len.toDouble()); if (st >= e) "" else s.substring(st.toInt(), e.toInt()) }
        method(P, "toUpperCase", 0) { t, _, _ -> str(t, "toUpperCase").uppercase(java.util.Locale.ROOT) }
        method(P, "toLowerCase", 0) { t, _, _ -> str(t, "toLowerCase").lowercase(java.util.Locale.ROOT) }
        method(P, "toLocaleUpperCase", 0) { t, _, _ -> str(t, "toLocaleUpperCase").uppercase() }
        method(P, "toLocaleLowerCase", 0) { t, _, _ -> str(t, "toLocaleLowerCase").lowercase() }
        val wsChars = "\t\n\u000b\u000c\r                  　﻿"
        method(P, "trim", 0) { t, _, _ -> str(t, "trim").trim { it in wsChars } }
        method(P, "trimStart", 0) { t, _, _ -> str(t, "trimStart").trimStart { it in wsChars } }
        method(P, "trimEnd", 0) { t, _, _ -> str(t, "trimEnd").trimEnd { it in wsChars } }
        P.defineData("trimLeft", P.getOwnData("trimStart"), PWC); P.defineData("trimRight", P.getOwnData("trimEnd"), PWC)
        fun pad(t: Any?, a: Array<Any?>, start: Boolean): String {
            val s = str(t, "pad"); val max = JS.toLength(a.arg(0)); if (max <= s.length) return s
            val filler = if (a.arg(1) === Undefined) " " else JS.toString(a.arg(1)); if (filler.isEmpty()) return s
            if (max > JS.MAX_STRING) throw rangeError("Invalid string length")
            val need = (max - s.length).toInt(); val sb = StringBuilder(); while (sb.length < need) sb.append(filler); sb.setLength(need)
            return if (start) sb.toString() + s else s + sb.toString()
        }
        method(P, "padStart", 2) { t, a, _ -> pad(t, a, true) }
        method(P, "padEnd", 2) { t, a, _ -> pad(t, a, false) }
        method(P, "repeat", 1) { t, a, _ -> val s = str(t, "repeat"); val n = JS.toIntegerOrInfinity(a.arg(0)); if (n < 0 || n.isInfinite()) throw rangeError("Invalid count value: ${JS.toStringSafe(a.arg(0))}"); if (s.length * n > JS.MAX_STRING) throw rangeError("Invalid string length"); s.repeat(n.toInt()) }
        method(P, "concat", 1) { t, a, _ -> val sb = StringBuilder(str(t, "concat")); for (v in a) sb.append(JS.toString(v)); sb.toString() }
        method(P, "localeCompare", 1) { t, a, _ -> val c = java.text.Collator.getInstance(); c.compare(str(t, "localeCompare"), JS.toString(a.arg(0))).toDouble().let { if (it < 0) -1.0 else if (it > 0) 1.0 else 0.0 } }
        method(P, "normalize", 0) { t, a, _ -> val s = str(t, "normalize"); val f = if (a.arg(0) === Undefined) "NFC" else JS.toString(a.arg(0)); val form = when (f) { "NFC" -> Normalizer.Form.NFC; "NFD" -> Normalizer.Form.NFD; "NFKC" -> Normalizer.Form.NFKC; "NFKD" -> Normalizer.Form.NFKD; else -> throw rangeError("The normalization form should be one of NFC, NFD, NFKC, NFKD.") }; Normalizer.normalize(s, form) }
        method(P, "isWellFormed", 0) { t, _, _ -> val s = str(t, "isWellFormed"); var ok = true; var i = 0; while (i < s.length) { val c = s[i]; if (Character.isHighSurrogate(c)) { if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) i++ else { ok = false; break } } else if (Character.isLowSurrogate(c)) { ok = false; break }; i++ }; ok }
        method(P, "toWellFormed", 0) { t, _, _ -> val s = str(t, "toWellFormed"); val sb = StringBuilder(); var i = 0; while (i < s.length) { val c = s[i]; if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { sb.append(c).append(s[i + 1]); i += 2; continue }; sb.append(if (Character.isSurrogate(c)) '�' else c); i++ }; sb.toString() }
        method(P, "split", 2) { t, a, _ ->
            if (JS.isNullish(t)) throw typeError("String.prototype.split called on null or undefined")
            val sep = a.arg(0)
            if (sep is JSObject) { val sp = vm.getMethod(sep, symSplit); if (sp != null) return@method call(sp, sep, arrayOf(t, a.arg(1))) }
            val s = JS.toString(t)
            val lim = if (a.arg(1) === Undefined) Long.MAX_VALUE else JS.toUint32(a.arg(1))
            val sepStr = JS.toString(sep)
            if (lim == 0L) return@method newArray()
            if (sep === Undefined) return@method newArray(listOf(s))
            if (sepStr.isEmpty()) return@method newArray(s.map { it.toString() }.take(minOf(lim, s.length.toLong()).toInt()))
            val out = ArrayList<Any?>(); var p = 0
            while (true) { val q = s.indexOf(sepStr, p); if (q < 0) break; out.add(s.substring(p, q)); if (out.size.toLong() >= lim) return@method newArray(out); p = q + sepStr.length }
            out.add(s.substring(p)); newArray(out.take(minOf(lim, out.size.toLong()).toInt()))
        }
        method(P, "replace", 2) { t, a, _ ->
            if (JS.isNullish(t)) throw typeError("String.prototype.replace called on null or undefined")
            val pat = a.arg(0)
            if (pat is JSObject) { val rp = vm.getMethod(pat, symReplace); if (rp != null) return@method call(rp, pat, arrayOf(t, a.arg(1))) }
            val s = JS.toString(t); val p = JS.toString(pat); val rep = a.arg(1)
            val repStr = if (JS.isCallable(rep)) "" else JS.toString(rep)
            val idx = s.indexOf(p); if (idx < 0) return@method s
            val replacement = if (JS.isCallable(rep)) JS.toString(call(rep, Undefined, arrayOf(p, idx.toDouble(), s))) else substitution(p, s, idx, emptyList(), null, repStr)
            s.substring(0, idx) + replacement + s.substring(idx + p.length)
        }
        method(P, "replaceAll", 2) { t, a, _ ->
            if (JS.isNullish(t)) throw typeError("String.prototype.replaceAll called on null or undefined")
            val pat = a.arg(0)
            if (pat is JSObject) {
                if ((pat.get(symMatch, pat).let { if (it !== Undefined) JS.toBoolean(it) else pat is JSRegExp })) { val fl = JS.toString(pat.get("flags", pat)); if ('g' !in fl) throw typeError("String.prototype.replaceAll called with a non-global RegExp argument") }
                val rp = vm.getMethod(pat, symReplace); if (rp != null) return@method call(rp, pat, arrayOf(t, a.arg(1)))
            }
            val s = JS.toString(t); val p = JS.toString(pat); val rep = a.arg(1); val fn = JS.isCallable(rep); val repStr = if (fn) "" else JS.toString(rep)
            val positions = ArrayList<Int>(); val adv = maxOf(1, p.length); var i = s.indexOf(p, 0)
            while (i >= 0) { positions.add(i); i = if (i + adv > s.length) -1 else s.indexOf(p, i + adv) }
            val sb = StringBuilder(); var end = 0
            for (pos in positions) { sb.append(s, end, pos); sb.append(if (fn) JS.toString(call(rep, Undefined, arrayOf(p, pos.toDouble(), s))) else substitution(p, s, pos, emptyList(), null, repStr)); end = pos + p.length }
            if (end < s.length) sb.append(s, end, s.length)
            sb.toString()
        }
        fun regexCall(t: Any?, a: Array<Any?>, sym: JSSymbol, name: String, flags: String): Any? {
            if (JS.isNullish(t)) throw typeError("String.prototype.$name called on null or undefined")
            val rx = a.arg(0)
            if (rx is JSObject) {
                if (name == "matchAll" && (rx.get(symMatch, rx).let { if (it !== Undefined) JS.toBoolean(it) else rx is JSRegExp })) { val fl = JS.toString(rx.get("flags", rx)); if ('g' !in fl) throw typeError("String.prototype.matchAll called with a non-global RegExp argument") }
                val m = vm.getMethod(rx, sym); if (m != null) return call(m, rx, arrayOf(t))
            }
            val s = JS.toString(t)
            val re = newRegExp(if (rx === Undefined) "(?:)" else JS.toString(rx), flags)
            return call(re.get(sym, re), re, arrayOf(s))
        }
        method(P, "match", 1) { t, a, _ -> regexCall(t, a, symMatch, "match", "") }
        method(P, "matchAll", 1) { t, a, _ -> regexCall(t, a, symMatchAll, "matchAll", "g") }
        method(P, "search", 1) { t, a, _ -> regexCall(t, a, symSearch, "search", "") }
        method(P, symIterator, "[Symbol.iterator]", 0) { t, _, _ -> JSStringIterator(stringIterProto, str(t, "[Symbol.iterator]")) }
        method(stringIterProto, "next", 0) { t, _, _ ->
            val it = t as? JSStringIterator ?: throw typeError("next called on incompatible receiver")
            if (it.i >= it.s.length) iterResult(Undefined, true)
            else { val cp = it.s.codePointAt(it.i); val n = Character.charCount(cp); val v = it.s.substring(it.i, it.i + n); it.i += n; iterResult(v, false) }
        }
        stringIterProto.defineData(symToStringTag, "String Iterator", PC)
        // HTML methods (Annex B)
        for ((n, tag, attr) in listOf(Triple("anchor", "a", "name"), Triple("big", "big", ""), Triple("blink", "blink", ""), Triple("bold", "b", ""), Triple("fixed", "tt", ""), Triple("fontcolor", "font", "color"), Triple("fontsize", "font", "size"), Triple("italics", "i", ""), Triple("link", "a", "href"), Triple("small", "small", ""), Triple("strike", "strike", ""), Triple("sub", "sub", ""), Triple("sup", "sup", "")))
            method(P, n, if (attr.isEmpty()) 0 else 1) { t, a, _ -> val s = str(t, n); if (attr.isEmpty()) "<$tag>$s</$tag>" else "<$tag $attr=\"${JS.toString(a.arg(0)).replace("\"", "&quot;")}\">$s</$tag>" }
    }

    // per-realm state lives in the realm: a static WeakHashMap<Realm, JSObject> never let go of the realm (its value reaches the realm through its native functions), so every page's whole object graph stayed alive
    private val Realm.stringIterProto: JSObject get() = slots.getOrPut("stringIterProto") { JSObject(iteratorProto) } as JSObject

    /** GetSubstitution for replacement patterns. */
    fun substitution(matched: String, str: String, pos: Int, caps: List<Any?>, groups: JSObject?, rep: String): String {
        if (!rep.contains('$')) return rep
        val sb = StringBuilder(); var i = 0
        val m = caps.size
        while (i < rep.length) {
            val c = rep[i]
            if (c != '$' || i + 1 >= rep.length) { sb.append(c); i++; continue }
            val n = rep[i + 1]
            when {
                n == '$' -> { sb.append('$'); i += 2 }
                n == '&' -> { sb.append(matched); i += 2 }
                n == '`' -> { sb.append(str, 0, pos); i += 2 }
                n == '\'' -> { val e = minOf(str.length, pos + matched.length); sb.append(str, e, str.length); i += 2 }
                n.isDigit() -> {
                    val two = if (i + 2 < rep.length && rep[i + 2].isDigit()) rep.substring(i + 1, i + 3).toInt() else -1
                    if (two in 1..m) { val v = caps[two - 1]; if (v !== Undefined) sb.append(JS.toString(v)); i += 3 }
                    else { val one = n - '0'; if (one in 1..m) { val v = caps[one - 1]; if (v !== Undefined) sb.append(JS.toString(v)); i += 2 } else { sb.append('$').append(n); i += 2 } }
                }
                n == '<' -> {
                    if (groups == null) { sb.append("$<"); i += 2 }
                    else { val e = rep.indexOf('>', i); if (e < 0) { sb.append("$<"); i += 2 } else { val v = groups.get(rep.substring(i + 2, e), groups); if (v !== Undefined) sb.append(JS.toString(v)); i = e + 1 } }
                }
                else -> { sb.append('$'); i++ }
            }
        }
        return sb.toString()
    }
}
