package app.palladium.engine.css

import kotlin.math.*

/** Context needed to turn relative units into pixels. */
class UnitCtx(val fontSize: Double, val rootFontSize: Double, val vw: Double, val vh: Double, val parentFontSize: Double = fontSize)

sealed class Len {
    object Auto : Len()
    /** px + pct% of base */
    data class Abs(val px: Double, val pct: Double = 0.0) : Len()
    class Fn(val fn: String, val args: List<Len>) : Len()
    class Keyword(val name: String) : Len() // min-content, max-content, fit-content, stretch
    class Mul(val a: Len, val k: Double) : Len()
    class Sum(val a: Len, val b: Len) : Len()

    val isAuto get() = this is Auto
    val hasPct: Boolean get() = when (this) { is Abs -> pct != 0.0; is Fn -> args.any { it.hasPct }; is Mul -> a.hasPct; is Sum -> a.hasPct || b.hasPct; else -> false }

    fun resolve(base: Double, auto: Double = 0.0): Double = when (this) {
        Auto -> auto
        is Abs -> px + pct * base / 100.0
        is Keyword -> auto
        is Mul -> a.resolve(base, auto) * k
        is Sum -> a.resolve(base, auto) + b.resolve(base, auto)
        is Fn -> {
            val v = args.map { it.resolve(base, auto) }
            when (fn) {
                "min" -> v.minOrNull() ?: 0.0
                "max" -> v.maxOrNull() ?: 0.0
                "clamp" -> if (v.size == 3) max(v[0], min(v[1], v[2])) else v.firstOrNull() ?: 0.0
                else -> v.firstOrNull() ?: 0.0
            }
        }
    }

    companion object {
        /**
         * Not a field of Len's own static initializer: creating an Abs there made Len's initialization wait for Abs's while a thread
         * initializing Abs waits for its superclass Len, a class-initialization deadlock when the layout and script threads first
         * touch lengths at the same moment (it froze a cold desktop load for good). [Zero] is initialized on first use, after Len.
         */
        val ZERO: Abs get() = Zero.v
        fun px(v: Double) = Abs(v)
    }
    private object Zero { val v = Abs(0.0) }
}

object Color {
    const val TRANSPARENT = 0
    const val BLACK = 0xFF000000.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()
    /** Sentinel for currentcolor; resolved at style-compute time. */
    const val CURRENT = 0x01234567

    fun argb(a: Int, r: Int, g: Int, b: Int) = (a.coerceIn(0, 255) shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    fun alpha(c: Int) = (c ushr 24) and 0xFF
    fun red(c: Int) = (c shr 16) and 0xFF
    fun green(c: Int) = (c shr 8) and 0xFF
    fun blue(c: Int) = c and 0xFF
    fun withAlpha(c: Int, f: Double) = (c and 0xFFFFFF) or ((alpha(c) * f).roundToInt().coerceIn(0, 255) shl 24)

    fun parse(v0: String): Int? {
        val v = v0.trim().lowercase()
        if (v.isEmpty()) return null
        if (v == "currentcolor") return CURRENT
        if (v == "transparent") return TRANSPARENT
        if (v[0] == '#') return hex(v.substring(1))
        val paren = v.indexOf('(')
        if (paren > 0 && v.endsWith(")")) return func(v.substring(0, paren), v.substring(paren + 1, v.length - 1))
        return NAMED[v]
    }

    private fun hex(h: String): Int? {
        if (!h.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return when (h.length) {
            3 -> argb(255, h[0].digitToInt(16) * 17, h[1].digitToInt(16) * 17, h[2].digitToInt(16) * 17)
            4 -> argb(h[3].digitToInt(16) * 17, h[0].digitToInt(16) * 17, h[1].digitToInt(16) * 17, h[2].digitToInt(16) * 17)
            6 -> argb(255, h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
            8 -> argb(h.substring(6, 8).toInt(16), h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
            else -> null
        }
    }

    private fun comps(args: String): List<String> {
        val a = args.replace("/", " / ").replace(",", " ")
        return a.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }
    private fun num(t: String, pctScale: Double): Double? {
        val x = t.lowercase()
        if (x == "none") return 0.0
        return if (x.endsWith("%")) x.dropLast(1).toDoubleOrNull()?.let { it / 100.0 * pctScale } else x.toDoubleOrNull()
    }
    private fun alphaOf(parts: List<String>): Double {
        val si = parts.indexOf("/")
        val t = if (si >= 0) parts.getOrNull(si + 1) else parts.getOrNull(3)
        return t?.let { num(it, 1.0) }?.coerceIn(0.0, 1.0) ?: 1.0
    }
    private fun hueOf(t: String): Double? {
        val x = t.lowercase()
        return when {
            x.endsWith("deg") -> x.dropLast(3).toDoubleOrNull()
            x.endsWith("grad") -> x.dropLast(4).toDoubleOrNull()?.times(0.9)
            x.endsWith("rad") -> x.dropLast(3).toDoubleOrNull()?.times(180 / PI)
            x.endsWith("turn") -> x.dropLast(4).toDoubleOrNull()?.times(360)
            x == "none" -> 0.0
            else -> x.toDoubleOrNull()
        }
    }

    private fun func(name: String, args: String): Int? {
        val p = comps(args)
        when (name) {
            "rgb", "rgba" -> {
                if (p.size < 3) return null
                val r = num(p[0], 255.0) ?: return null; val g = num(p[1], 255.0) ?: return null; val b = num(p[2], 255.0) ?: return null
                return argb((alphaOf(p) * 255).roundToInt(), r.roundToInt(), g.roundToInt(), b.roundToInt())
            }
            "hsl", "hsla" -> {
                if (p.size < 3) return null
                val h = hueOf(p[0]) ?: return null; val s = num(p[1], 1.0) ?: return null; val l = num(p[2], 1.0) ?: return null
                return hsl(h, s.coerceIn(0.0, 1.0), l.coerceIn(0.0, 1.0), alphaOf(p))
            }
            "hwb" -> {
                if (p.size < 3) return null
                val h = hueOf(p[0]) ?: return null; var w = num(p[1], 1.0) ?: return null; var bl = num(p[2], 1.0) ?: return null
                if (w + bl >= 1) { val g = w / (w + bl); return argb((alphaOf(p) * 255).roundToInt(), (g * 255).roundToInt(), (g * 255).roundToInt(), (g * 255).roundToInt()) }
                val base = hsl(h, 1.0, 0.5, 1.0)
                fun f(c: Int) = ((c / 255.0 * (1 - w - bl) + w) * 255).roundToInt()
                return argb((alphaOf(p) * 255).roundToInt(), f(red(base)), f(green(base)), f(blue(base)))
            }
            "oklab", "oklch" -> {
                if (p.size < 3) return null
                val L = num(p[0], 1.0) ?: return null
                var a: Double; var b: Double
                if (name == "oklab") { a = num(p[1], 0.4) ?: return null; b = num(p[2], 0.4) ?: return null }
                else { val c = num(p[1], 0.4) ?: return null; val h = (hueOf(p[2]) ?: return null) * PI / 180; a = c * cos(h); b = c * sin(h) }
                return oklab(L, a, b, alphaOf(p))
            }
            "lab", "lch" -> {
                if (p.size < 3) return null
                val L = num(p[0], 100.0) ?: return null
                val a: Double; val b: Double
                if (name == "lab") { a = num(p[1], 125.0) ?: return null; b = num(p[2], 125.0) ?: return null }
                else { val c = num(p[1], 150.0) ?: return null; val h = (hueOf(p[2]) ?: return null) * PI / 180; a = c * cos(h); b = c * sin(h) }
                return lab(L, a, b, alphaOf(p))
            }
            "color" -> {
                if (p.size < 4) return null
                val sp = p[0]
                val r = num(p[1], 1.0) ?: return null; val g = num(p[2], 1.0) ?: return null; val b = num(p[3], 1.0) ?: return null
                val al = alphaOf(p)
                return if (sp == "srgb") argb((al * 255).roundToInt(), (r * 255).roundToInt(), (g * 255).roundToInt(), (b * 255).roundToInt())
                else if (sp == "display-p3" || sp == "srgb-linear") argb((al * 255).roundToInt(), (r * 255).roundToInt(), (g * 255).roundToInt(), (b * 255).roundToInt()) else null
            }
            "color-mix" -> return colorMix(args)
        }
        return null
    }

    private fun colorMix(args: String): Int? {
        val parts = TopLevel.splitComma(args)
        if (parts.size < 3) return null
        fun item(s: String): Pair<Int, Double?>? {
            val t = TopLevel.splitSpace(s.trim())
            val pct = t.firstOrNull { it.endsWith("%") }?.dropLast(1)?.toDoubleOrNull()?.div(100)
            val col = parse(t.filter { !it.endsWith("%") }.joinToString(" ")) ?: return null
            return col to pct
        }
        val a = item(parts[1]) ?: return null; val b = item(parts[2]) ?: return null
        var pa = a.second; var pb = b.second
        if (pa == null && pb == null) { pa = 0.5; pb = 0.5 } else if (pa == null) pa = 1 - pb!! else if (pb == null) pb = 1 - pa
        val sum = pa + pb!!
        val wa = pa / sum; val wb = pb / sum
        val alpha = alpha(a.first) / 255.0 * wa + alpha(b.first) / 255.0 * wb
        fun mix(x: Int, y: Int) = (x * wa + y * wb).roundToInt()
        return argb((alpha * sum.coerceAtMost(1.0) * 255).roundToInt(), mix(red(a.first), red(b.first)), mix(green(a.first), green(b.first)), mix(blue(a.first), blue(b.first)))
    }

    fun hsl(h0: Double, s: Double, l: Double, a: Double): Int {
        val h = ((h0 % 360) + 360) % 360 / 360.0
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun hue(t0: Double): Double { var t = t0; if (t < 0) t += 1; if (t > 1) t -= 1; return when { t < 1.0 / 6 -> p + (q - p) * 6 * t; t < 0.5 -> q; t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6; else -> p } }
        return argb((a * 255).roundToInt(), (hue(h + 1.0 / 3) * 255).roundToInt(), (hue(h) * 255).roundToInt(), (hue(h - 1.0 / 3) * 255).roundToInt())
    }
    private fun gamma(c: Double): Int { val v = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055; return (v.coerceIn(0.0, 1.0) * 255).roundToInt() }
    fun oklab(L: Double, a: Double, b: Double, alpha: Double): Int {
        val l_ = L + 0.3963377774 * a + 0.2158037573 * b
        val m_ = L - 0.1055613458 * a - 0.0638541728 * b
        val s_ = L - 0.0894841775 * a - 1.2914855480 * b
        val l = l_ * l_ * l_; val m = m_ * m_ * m_; val s = s_ * s_ * s_
        val r = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s
        val g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s
        val bl = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
        return argb((alpha * 255).roundToInt(), gamma(r), gamma(g), gamma(bl))
    }
    fun lab(L: Double, a: Double, b: Double, alpha: Double): Int {
        val fy = (L + 16) / 116; val fx = fy + a / 500; val fz = fy - b / 200
        fun f(t: Double) = if (t * t * t > 0.008856) t * t * t else (t - 16.0 / 116) / 7.787
        val X = 0.96422 * f(fx); val Y = f(fy); val Z = 0.82521 * f(fz)
        val r = 3.1338561 * X - 1.6168667 * Y - 0.4906146 * Z
        val g = -0.9787684 * X + 1.9161415 * Y + 0.0334540 * Z
        val bl = 0.0719453 * X - 0.2289914 * Y + 1.4052427 * Z
        return argb((alpha * 255).roundToInt(), gamma(r), gamma(g), gamma(bl))
    }

    val NAMED: Map<String, Int> = run {
        val s = "aliceblue f0f8ff antiquewhite faebd7 aqua 00ffff aquamarine 7fffd4 azure f0ffff beige f5f5dc bisque ffe4c4 black 000000 blanchedalmond ffebcd blue 0000ff blueviolet 8a2be2 brown a52a2a burlywood deb887 cadetblue 5f9ea0 chartreuse 7fff00 chocolate d2691e coral ff7f50 cornflowerblue 6495ed cornsilk fff8dc crimson dc143c cyan 00ffff darkblue 00008b darkcyan 008b8b darkgoldenrod b8860b darkgray a9a9a9 darkgreen 006400 darkgrey a9a9a9 darkkhaki bdb76b darkmagenta 8b008b darkolivegreen 556b2f darkorange ff8c00 darkorchid 9932cc darkred 8b0000 darksalmon e9967a darkseagreen 8fbc8f darkslateblue 483d8b darkslategray 2f4f4f darkslategrey 2f4f4f darkturquoise 00ced1 darkviolet 9400d3 deeppink ff1493 deepskyblue 00bfff dimgray 696969 dimgrey 696969 dodgerblue 1e90ff firebrick b22222 floralwhite fffaf0 forestgreen 228b22 fuchsia ff00ff gainsboro dcdcdc ghostwhite f8f8ff gold ffd700 goldenrod daa520 gray 808080 green 008000 greenyellow adff2f grey 808080 honeydew f0fff0 hotpink ff69b4 indianred cd5c5c indigo 4b0082 ivory fffff0 khaki f0e68c lavender e6e6fa lavenderblush fff0f5 lawngreen 7cfc00 lemonchiffon fffacd lightblue add8e6 lightcoral f08080 lightcyan e0ffff lightgoldenrodyellow fafad2 lightgray d3d3d3 lightgreen 90ee90 lightgrey d3d3d3 lightpink ffb6c1 lightsalmon ffa07a lightseagreen 20b2aa lightskyblue 87cefa lightslategray 778899 lightslategrey 778899 lightsteelblue b0c4de lightyellow ffffe0 lime 00ff00 limegreen 32cd32 linen faf0e6 magenta ff00ff maroon 800000 mediumaquamarine 66cdaa mediumblue 0000cd mediumorchid ba55d3 mediumpurple 9370db mediumseagreen 3cb371 mediumslateblue 7b68ee mediumspringgreen 00fa9a mediumturquoise 48d1cc mediumvioletred c71585 midnightblue 191970 mintcream f5fffa mistyrose ffe4e1 moccasin ffe4b5 navajowhite ffdead navy 000080 oldlace fdf5e6 olive 808000 olivedrab 6b8e23 orange ffa500 orangered ff4500 orchid da70d6 palegoldenrod eee8aa palegreen 98fb98 paleturquoise afeeee palevioletred db7093 papayawhip ffefd5 peachpuff ffdab9 peru cd853f pink ffc0cb plum dda0dd powderblue b0e0e6 purple 800080 rebeccapurple 663399 red ff0000 rosybrown bc8f8f royalblue 4169e1 saddlebrown 8b4513 salmon fa8072 sandybrown f4a460 seagreen 2e8b57 seashell fff5ee sienna a0522d silver c0c0c0 skyblue 87ceeb slateblue 6a5acd slategray 708090 slategrey 708090 snow fffafa springgreen 00ff7f steelblue 4682b4 tan d2b48c teal 008080 thistle d8bfd8 tomato ff6347 turquoise 40e0d0 violet ee82ee wheat f5deb3 white ffffff whitesmoke f5f5f5 yellow ffff00 yellowgreen 9acd32"
        val t = s.split(' '); val m = HashMap<String, Int>()
        for (i in t.indices step 2) m[t[i]] = argb(255, t[i + 1].substring(0, 2).toInt(16), t[i + 1].substring(2, 4).toInt(16), t[i + 1].substring(4, 6).toInt(16))
        m
    }
}

object TopLevel {
    fun splitSpace(s: String): List<String> = split(s) { it.isWhitespace() }
    fun splitComma(s: String): List<String> = split(s, keepEmpty = true) { it == ',' }
    fun splitSlash(s: String): List<String> = split(s, keepEmpty = true) { it == '/' }

    private fun split(s: String, keepEmpty: Boolean = false, isSep: (Char) -> Boolean): List<String> {
        val out = ArrayList<String>(); var depth = 0; var st = 0; var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '"' || c == '\'') { i++; while (i < s.length && s[i] != c) { if (s[i] == '\\') i++; i++ } }
            else if (c == '(' || c == '[') depth++
            else if (c == ')' || c == ']') depth--
            else if (depth == 0 && isSep(c)) { val t = s.substring(st, i).trim(); if (t.isNotEmpty() || keepEmpty) out.add(t); st = i + 1 }
            i++
        }
        val t = s.substring(minOf(st, s.length)).trim()
        if (t.isNotEmpty() || (keepEmpty && out.isNotEmpty())) out.add(t)
        return out
    }
}

object LenParser {
    /** Parse a length / percentage / calc / keyword; relative units are resolved via [u]. */
    fun parse(v0: String, u: UnitCtx, allowNumberAsPx: Boolean = false): Len? {
        val v = v0.trim()
        if (v.isEmpty()) return null
        val lv = v.lowercase()
        if (lv == "auto") return Len.Auto
        if (lv == "min-content" || lv == "max-content" || lv == "fit-content" || lv == "stretch" || lv == "-webkit-fill-available" || lv == "-moz-available") return Len.Keyword(if (lv.startsWith("-")) "stretch" else lv)
        if (lv.startsWith("fit-content(")) return Len.Keyword("fit-content")
        if (lv.contains('(')) return func(lv, u)
        return dim(lv, u, allowNumberAsPx)
    }

    fun dim(lv: String, u: UnitCtx, allowNumberAsPx: Boolean = false): Len? {
        var i = 0
        if (i < lv.length && (lv[i] == '+' || lv[i] == '-')) i++
        while (i < lv.length && (lv[i].isDigit() || lv[i] == '.')) i++
        if (i < lv.length && lv[i] == 'e' && i + 1 < lv.length && (lv[i + 1].isDigit() || lv[i + 1] == '-' || lv[i + 1] == '+')) { i++; if (lv[i] == '-' || lv[i] == '+') i++; while (i < lv.length && lv[i].isDigit()) i++ }
        if (i == 0) return null
        // the prefix holds only sign, digits, '.' and an exponent: parseDouble is enough (toDoubleOrNull screens with a regex, slow in style hot paths)
        val n = try { java.lang.Double.parseDouble(lv.substring(0, i)) } catch (e: NumberFormatException) { return null }
        val unit = lv.substring(i)
        val px = when (unit) {
            "" -> if (n == 0.0 || allowNumberAsPx) n else return null
            "px" -> n
            "%" -> return Len.Abs(0.0, n)
            "em" -> n * u.fontSize
            "rem" -> n * u.rootFontSize
            "ex" -> n * u.fontSize * 0.5
            "ch" -> n * u.fontSize * 0.5
            "lh" -> n * u.fontSize * 1.2
            "pt" -> n * 96.0 / 72
            "pc" -> n * 16
            "in" -> n * 96
            "cm" -> n * 96 / 2.54
            "mm" -> n * 96 / 25.4
            "q" -> n * 96 / 101.6
            "vw", "svw", "lvw", "dvw" -> n * u.vw / 100
            "vh", "svh", "lvh", "dvh" -> n * u.vh / 100
            "vmin" -> n * min(u.vw, u.vh) / 100
            "vmax" -> n * max(u.vw, u.vh) / 100
            else -> return null
        }
        return Len.Abs(px)
    }

    private fun func(lv: String, u: UnitCtx): Len? {
        val p = lv.indexOf('(')
        val name = lv.substring(0, p).trim()
        if (!lv.endsWith(")")) return null
        val inner = lv.substring(p + 1, lv.length - 1)
        return when (name) {
            "calc", "-webkit-calc", "-moz-calc", "" -> Calc(inner, u).parse()
            "min", "max" -> Len.Fn(name, TopLevel.splitComma(inner).map { Calc(it, u).parse() ?: return null })
            "clamp" -> { val a = TopLevel.splitComma(inner).map { Calc(it, u).parse() ?: return null }; if (a.size == 3) Len.Fn("clamp", a) else null }
            else -> null
        }
    }

    /** Tiny calc() parser producing Len expression trees. Numbers are tracked as unitless Len.Abs flagged via [num]. */
    private class Calc(val s: String, val u: UnitCtx) {
        var i = 0
        private class V(val len: Len?, val num: Double?)
        fun parse(): Len? { val v = expr() ?: return null; skip(); return if (i == s.length) v.len ?: v.num?.let { Len.Abs(it) } else null }
        private fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun expr(): V? {
            var l = term() ?: return null
            while (true) {
                skip()
                if (i >= s.length) return l
                val op = s[i]
                if (op != '+' && op != '-') return l
                i++
                val r = term() ?: return null
                l = add(l, r, op == '-') ?: return null
            }
        }
        private fun add(a: V, b: V, sub: Boolean): V? {
            if (a.num != null && b.num != null) return V(null, if (sub) a.num - b.num else a.num + b.num)
            val x = a.len ?: return null; val y = b.len ?: return null
            return V(Len.Sum(x, if (sub) Len.Mul(y, -1.0) else y), null)
        }
        private fun term(): V? {
            var l = factor() ?: return null
            while (true) {
                skip()
                if (i >= s.length) return l
                val op = s[i]
                if (op != '*' && op != '/') return l
                i++
                val r = factor() ?: return null
                l = if (op == '*') {
                    when { l.num != null && r.num != null -> V(null, l.num * r.num); l.num != null -> V(Len.Mul(r.len!!, l.num), null); r.num != null -> V(Len.Mul(l.len!!, r.num), null); else -> return null }
                } else { if (r.num == null || r.num == 0.0) return null; if (l.num != null) V(null, l.num / r.num) else V(Len.Mul(l.len!!, 1 / r.num), null) }
            }
        }
        private fun factor(): V? {
            skip()
            if (i >= s.length) return null
            if (s[i] == '(') { i++; val e = expr(); skip(); if (i < s.length && s[i] == ')') i++ else return null; return e }
            val st = i
            if (s[i] == '+' || s[i] == '-') i++
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '.' || s[i] == '%' || s[i] == '(' && false)) {
                // function call (nested calc/min/max/clamp/var already substituted)
                i++
            }
            if (i < s.length && s[i] == '(') {
                var depth = 0; val fs = st
                while (i < s.length) { if (s[i] == '(') depth++ else if (s[i] == ')') { depth--; if (depth == 0) { i++; break } }; i++ }
                val len = parse(s.substring(fs, i), u) ?: return null
                return V(len, null)
            }
            val tok = s.substring(st, i)
            tok.toDoubleOrNull()?.let { return V(null, it) }
            if (tok == "pi") return V(null, PI)
            if (tok == "e") return V(null, E)
            val d = dim(tok, u) ?: return null
            return V(d, null)
        }
    }
}
