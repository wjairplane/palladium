package app.palladium.engine.page

import app.palladium.engine.css.Env
import app.palladium.engine.css.MediaEval
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.ImageChoice
import app.palladium.engine.layout.UrlUtil

/**
 * HTML's "select an image source" for `<img>`: the `<source>`s of a `<picture>` before it (first whose `type` we can decode and
 * `media` matches), else the img's own `srcset`/`sizes`/`src`; candidates carry a density (`2x`) or a width (`480w`, turned into a
 * density with the slot `sizes` gives); the lowest density that covers the device's pixel ratio wins, else the highest.
 */
object ImageSelect {
    private class Cand(val url: String, val density: Double?, val width: Double?)

    /** What the page asks of the choice: its viewport (for `sizes` and `media`), pixel ratio and the types it can decode. */
    class Context(val env: Env, val baseUrl: String, val types: Set<String>)

    /** The types a platform's Accept header names outright (`image/webp`); a wildcard names none. */
    fun typesOf(accept: String): Set<String> = accept.split(',').map { it.substringBefore(';').trim().lowercase() }.filter { it.startsWith("image/") && !it.endsWith("*") }.toSet()

    fun choose(e: Element, cx: Context): ImageChoice? {
        var srcset: String? = null; var sizes: String? = null
        val pic = (e.parent as? Element)?.takeIf { it.isHtml("picture") }
        if (pic != null) {
            for (s in pic.childElements) {
                if (s === e) break
                if (!s.isHtml("source")) continue
                val ss = s.getAttribute("srcset")?.takeIf { it.isNotBlank() } ?: continue
                if (s.getAttribute("type")?.let { t -> t.substringBefore(';').trim().lowercase() !in cx.types } == true) continue
                if (s.getAttribute("media")?.let { m -> !MediaEval.matches(m, cx.env) } == true) continue
                srcset = ss; sizes = s.getAttribute("sizes"); break
            }
        }
        val own = srcset == null
        if (own) { srcset = e.getAttribute("srcset") ?: e.getAttribute("data-srcset"); sizes = e.getAttribute("sizes") }
        // a 1x1 GIF, an inline-SVG stand-in or "#" is a lazy loader's placeholder: the real address is in a data attribute
        var src = e.getAttribute("src")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:image/gif;base64,R0lGOD") && !it.startsWith("data:image/svg+xml;base64,PHN2Zy") && it != "#" }
        if (src == null && own) src = (e.getAttribute("data-src") ?: e.getAttribute("data-lazy-src") ?: e.getAttribute("data-original"))?.trim()?.takeIf { it.isNotEmpty() }
        val cands = ArrayList<Cand>(parseSrcset(srcset ?: ""))
        if (src != null && own && cands.none { it.width != null || it.density == 1.0 }) cands.add(Cand(src, 1.0, null))
        if (cands.isEmpty()) return src?.let { ImageChoice(UrlUtil.resolve(cx.baseUrl, it), 1.0) }
        val slot = if (cands.any { it.width != null }) slotWidth(sizes, cx.env) else 0.0
        val dens = cands.map { c -> c to (c.density ?: c.width?.let { w -> if (slot > 0) w / slot else 1.0 } ?: 1.0) }.sortedBy { it.second }
        val pick = dens.firstOrNull { it.second >= cx.env.resolution - 1e-9 } ?: dens.last()
        return ImageChoice(UrlUtil.resolve(cx.baseUrl, pick.first.url), pick.second.coerceAtLeast(0.01))
    }

    /** The spec's srcset parser: a URL may hold commas (`w_100,h_100`); a candidate ends at a comma outside parentheses. */
    private fun parseSrcset(s: String): List<Cand> {
        val out = ArrayList<Cand>(); var i = 0; val n = s.length
        while (i < n) {
            while (i < n && (s[i].isWhitespace() || s[i] == ',')) i++
            if (i >= n) break
            val st = i
            while (i < n && !s[i].isWhitespace()) i++
            var url = s.substring(st, i); var desc = ""
            if (url.endsWith(",")) url = url.trimEnd(',')
            else {
                val ds = i; var depth = 0
                while (i < n && !(s[i] == ',' && depth == 0)) { if (s[i] == '(') depth++ else if (s[i] == ')' && depth > 0) depth--; i++ }
                desc = s.substring(ds, i)
            }
            if (url.isEmpty()) continue
            var w: Double? = null; var x: Double? = null; var bad = false
            for (t in desc.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                val num = t.dropLast(1).toDoubleOrNull()
                when {
                    num == null || num < 0 -> bad = true
                    t.endsWith("w") && w == null && x == null -> if (num > 0 && num == Math.floor(num)) w = num else bad = true
                    t.endsWith("x") && x == null && w == null -> x = num
                    t.endsWith("h") -> {}
                    else -> bad = true
                }
            }
            if (!bad) out.add(Cand(url, x, w))
        }
        return out
    }

    /** `sizes`: the first entry whose media condition holds gives the slot's width in CSS px; none: 100vw. */
    fun slotWidth(sizes: String?, env: Env): Double {
        if (sizes.isNullOrBlank()) return env.vw
        for (entry in splitTop(sizes)) {
            val t = entry.trim(); if (t.isEmpty()) continue
            var k = t.length
            // the length is the last token, or the last function call (`calc(100vw - 2em)`)
            if (t.endsWith(")")) { var d = 0; k = t.length; for (j in t.indices.reversed()) { if (t[j] == ')') d++ else if (t[j] == '(') { d--; if (d == 0) { k = j; while (k > 0 && (t[k - 1].isLetter() || t[k - 1] == '-')) k--; break } } } }
            else k = t.lastIndexOf(' ') + 1
            val len = t.substring(k).trim(); val cond = t.substring(0, k).trim()
            if (cond.isNotEmpty() && !MediaEval.matches(cond, env)) continue
            return length(len, env)?.takeIf { it >= 0 } ?: continue
        }
        return env.vw
    }
    private fun splitTop(s: String): List<String> {
        val out = ArrayList<String>(); var d = 0; var st = 0
        for ((i, c) in s.withIndex()) { if (c == '(') d++ else if (c == ')') d-- else if (c == ',' && d == 0) { out.add(s.substring(st, i)); st = i + 1 } }
        out.add(s.substring(st)); return out
    }

    /** A CSS length for `sizes`: px, vw, vh, em, rem and `calc()`/`min()`/`max()`/`clamp()` of them; null if it isn't one. */
    private fun length(s: String, env: Env): Double? = try { Expr(s.trim().lowercase(), env).run() } catch (e: RuntimeException) { null }
    private class Expr(val s: String, val env: Env) {
        var p = 0
        fun run(): Double? { val v = sum(); return if (p == s.length) v else null }
        fun ws() { while (p < s.length && s[p] == ' ') p++ }
        fun sum(): Double { var v = prod(); while (true) { ws(); if (p < s.length && (s[p] == '+' || s[p] == '-') && s.getOrNull(p + 1) == ' ') { val op = s[p++]; val r = prod(); v = if (op == '+') v + r else v - r } else return v } }
        fun prod(): Double { var v = atom(); while (true) { ws(); if (p < s.length && (s[p] == '*' || s[p] == '/')) { val op = s[p++]; val r = atom(); v = if (op == '*') v * r else v / r } else return v } }
        fun args(): List<Double> { val l = ArrayList<Double>(); do { l.add(sum()); ws() } while (p < s.length && s[p] == ',' && ++p > 0); if (s.getOrNull(p) != ')') throw IllegalArgumentException(); p++; return l }
        fun atom(): Double {
            ws()
            if (s.getOrNull(p) == '(') { p++; val v = sum(); ws(); if (s.getOrNull(p) != ')') throw IllegalArgumentException(); p++; return v }
            val st = p
            while (p < s.length && (s[p].isLetterOrDigit() || s[p] == '.' || s[p] == '%' || s[p] == '-' && (p == st || s[p - 1] == 'e'))) p++
            val tok = s.substring(st, p)
            if (s.getOrNull(p) == '(') {
                p++; val a = args()
                return when (tok) { "calc", "" -> a[0]; "min" -> a.min(); "max" -> a.max(); "clamp" -> a[1].coerceIn(a[0], maxOf(a[0], a[2])); else -> throw IllegalArgumentException() }
            }
            val m = Regex("^(-?[0-9]*\\.?[0-9]+)([a-z%]*)$").find(tok) ?: throw IllegalArgumentException()
            val n = m.groupValues[1].toDouble()
            return when (m.groupValues[2]) { "px", "" -> n; "vw" -> n * env.vw / 100; "vh" -> n * env.vh / 100; "em", "rem" -> n * env.rootFontSize; "vmin" -> n * minOf(env.vw, env.vh) / 100; "vmax" -> n * maxOf(env.vw, env.vh) / 100; else -> throw IllegalArgumentException() }
        }
    }
}
