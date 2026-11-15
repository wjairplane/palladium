package app.palladium.engine.font

import app.palladium.engine.css.*

/** One entry of an `@font-face` `src` list: a `url()` with its `format()` and `tech()` hints, or a `local()` font name. */
class FontSrc(val url: String?, val local: String?, val format: String?, val techs: List<String>) {
    /** True if this platform's pipeline can use the entry (decided from the hints only; the bytes are sniffed anyway). */
    val supported: Boolean get() {
        if (local != null) return true
        if (format != null && format.lowercase() !in FORMATS) return false
        return techs.all { it.lowercase() in TECHS }
    }
    companion object {
        val FORMATS = setOf("woff2", "woff", "truetype", "opentype", "woff2-variations", "woff-variations", "truetype-variations", "opentype-variations", "collection")
        val TECHS = setOf("variations", "features-opentype", "palettes", "color-colrv0", "color-cbdt", "color-sbix")
    }
}

/**
 * A parsed `@font-face` rule. Weight, stretch and style are ranges as in CSS Fonts 4 (`font-weight: 100 900`); [unicodeRanges] is
 * pairs (lo, hi) of code points. Invalid descriptors keep their defaults, as browsers ignore them; a rule without a family or a
 * usable `src` is not a face at all ([parse] returns null).
 */
class FontFaceDef(
    val family: String, val sources: List<FontSrc>,
    val weightMin: Double = 400.0, val weightMax: Double = 400.0,
    val style: Style = Style.NORMAL, val obliqueMin: Double = 14.0, val obliqueMax: Double = 14.0,
    val stretchMin: Double = 100.0, val stretchMax: Double = 100.0,
    val unicodeRanges: IntArray = FULL_RANGE, val display: String = "auto", val variationSettings: String = "",
) {
    enum class Style { NORMAL, ITALIC, OBLIQUE }
    /** Index in the page's declaration order (later faces win where unicode-ranges overlap). */
    var order = 0
    /** Faces with the same descriptors form one composite face, whose unicode-ranges are alternatives. */
    fun sameCaps(o: FontFaceDef) = weightMin == o.weightMin && weightMax == o.weightMax && style == o.style && stretchMin == o.stretchMin && stretchMax == o.stretchMax
    fun covers(cp: Int): Boolean { val r = unicodeRanges; var i = 0; while (i < r.size) { if (cp >= r[i] && cp <= r[i + 1]) return true; i += 2 }; return false }
    val fullRange get() = unicodeRanges === FULL_RANGE

    companion object {
        val FULL_RANGE = intArrayOf(0, 0x10FFFF)

        fun parse(rule: FontFaceRule): FontFaceDef? {
            val d = HashMap<String, String>()
            for (decl in rule.decls) d[decl.prop.lowercase()] = decl.value.trim()
            return fromDescriptors(d, requireSrc = true)
        }

        /** The descriptors by name (`font-family`, `src`, `font-weight`...). Without [requireSrc] (a face whose data a script provides) `src` may be missing. */
        fun fromDescriptors(d: Map<String, String>, requireSrc: Boolean): FontFaceDef? {
            val family = d["font-family"]?.let { parseFamily(it) } ?: return null
            val sources = d["src"]?.let { parseSrc(it) } ?: if (requireSrc) return null else emptyList()
            if (sources.isEmpty() && requireSrc) return null
            var wMin = 400.0; var wMax = 400.0
            d["font-weight"]?.let { v -> parseWeight(v)?.let { wMin = it.first; wMax = it.second } }
            var style = Style.NORMAL; var oMin = 14.0; var oMax = 14.0
            d["font-style"]?.let { v -> parseStyle(v)?.let { style = it.first; oMin = it.second; oMax = it.third } }
            var sMin = 100.0; var sMax = 100.0
            d["font-stretch"]?.let { v -> parseStretch(v)?.let { sMin = it.first; sMax = it.second } }
            val ranges = d["unicode-range"]?.let { parseUnicodeRange(it) } ?: FULL_RANGE
            val display = d["font-display"]?.lowercase()?.takeIf { it in setOf("auto", "block", "swap", "fallback", "optional") } ?: "auto"
            return FontFaceDef(family, sources, wMin, wMax, style, oMin, oMax, sMin, sMax, ranges, display, d["font-variation-settings"] ?: "")
        }

        /** A family name: a quoted string, or identifiers joined by single spaces. Generic keywords are not valid names. */
        fun parseFamily(v: String): String? {
            val t = v.trim()
            if (t.isEmpty()) return null
            val name = if ((t[0] == '"' || t[0] == '\'') && t.length >= 2 && t.last() == t[0]) t.substring(1, t.length - 1) else Scan.splitWs(t).joinToString(" ")
            if (name.isEmpty() || (t[0] != '"' && t[0] != '\'' && name.lowercase() in GENERIC)) return null
            return name
        }
        val GENERIC = setOf("serif", "sans-serif", "monospace", "cursive", "fantasy", "system-ui", "ui-serif", "ui-sans-serif", "ui-monospace", "ui-rounded", "emoji", "math", "fangsong", "inherit", "initial", "unset", "default")

        fun parseSrc(v: String): List<FontSrc> {
            val out = ArrayList<FontSrc>()
            for (entry in TopLevel.splitComma(v)) {
                var url: String? = null; var local: String? = null; var format: String? = null; val techs = ArrayList<String>()
                var ok = true
                for (c in Scan.calls(entry, dash = true)) {
                    val arg = c.args.trim()
                    when (c.name.lowercase()) {
                        "url" -> url = unquote(arg)
                        "local" -> local = unquote(arg)
                        "format" -> format = unquote(arg.substringBefore(','))
                        "tech" -> for (t in TopLevel.splitComma(arg)) techs.add(unquote(t).trim())
                        else -> ok = false
                    }
                }
                if (!ok || (url == null && local == null)) continue
                out.add(FontSrc(url, local, format, techs))
            }
            return out
        }
        private fun unquote(s: String): String { val t = s.trim(); return if (t.length >= 2 && (t[0] == '"' || t[0] == '\'') && t.last() == t[0]) t.substring(1, t.length - 1) else t }

        private fun weightValue(t: String): Double? = when (t.lowercase()) { "normal" -> 400.0; "bold" -> 700.0; else -> t.toDoubleFast()?.takeIf { it in 1.0..1000.0 } }
        fun parseWeight(v: String): Pair<Double, Double>? {
            val p = Scan.splitWs(v)
            if (p.size == 1 && p[0].lowercase() == "auto") return 400.0 to 400.0
            if (p.size !in 1..2) return null
            val a = weightValue(p[0]) ?: return null
            val b = if (p.size == 2) weightValue(p[1]) ?: return null else a
            return minOf(a, b) to maxOf(a, b)
        }
        private fun stretchValue(t: String): Double? = when (t.lowercase()) {
            "ultra-condensed" -> 50.0; "extra-condensed" -> 62.5; "condensed" -> 75.0; "semi-condensed" -> 87.5; "normal" -> 100.0
            "semi-expanded" -> 112.5; "expanded" -> 125.0; "extra-expanded" -> 150.0; "ultra-expanded" -> 200.0
            else -> if (t.endsWith("%")) t.dropLast(1).toDoubleFast()?.takeIf { it >= 0 } else null
        }
        /** A `font-stretch` value (keyword or percentage) in percent; 100 if it is not understood. */
        fun stretchPercent(v: String): Double = stretchValue(v.trim()) ?: 100.0
        fun parseStretch(v: String): Pair<Double, Double>? {
            val p = Scan.splitWs(v)
            if (p.size == 1 && p[0].lowercase() == "auto") return 100.0 to 100.0
            if (p.size !in 1..2) return null
            val a = stretchValue(p[0]) ?: return null
            val b = if (p.size == 2) stretchValue(p[1]) ?: return null else a
            return minOf(a, b) to maxOf(a, b)
        }
        private fun angle(t: String): Double? = (if (t.lowercase().endsWith("deg")) t.dropLast(3) else null)?.toDoubleFast()?.takeIf { it in -90.0..90.0 }
        fun parseStyle(v: String): Triple<Style, Double, Double>? {
            val p = Scan.splitWs(v)
            return when (p.firstOrNull()?.lowercase()) {
                "normal" -> if (p.size == 1) Triple(Style.NORMAL, 14.0, 14.0) else null
                "italic" -> if (p.size == 1) Triple(Style.ITALIC, 14.0, 14.0) else null
                "auto" -> if (p.size == 1) Triple(Style.NORMAL, 14.0, 14.0) else null
                "oblique" -> when (p.size) {
                    1 -> Triple(Style.OBLIQUE, 14.0, 14.0)
                    2 -> angle(p[1])?.let { Triple(Style.OBLIQUE, it, it) }
                    3 -> { val a = angle(p[1]); val b = angle(p[2]); if (a != null && b != null) Triple(Style.OBLIQUE, minOf(a, b), maxOf(a, b)) else null }
                    else -> null
                }
                else -> null
            }
        }

        /** `U+26`, `U+0-7F`, `U+4??`, comma separated; null if any item is invalid (the descriptor is then ignored). */
        fun parseUnicodeRange(v: String): IntArray? {
            val out = ArrayList<Int>()
            for (item in TopLevel.splitComma(v)) {
                val t = item.trim()
                if (t.length < 3 || (t[0] != 'U' && t[0] != 'u') || t[1] != '+') return null
                val body = t.substring(2)
                var lo: Int; var hi: Int
                try {
                    if (body.contains('?')) {
                        if (body.length > 6 || body.any { it != '?' && Character.digit(it, 16) < 0 } || body.substringAfter('?').any { it != '?' }) return null
                        lo = body.replace('?', '0').toInt(16); hi = body.replace('?', 'F').toInt(16)
                    } else if (body.contains('-')) {
                        val a = body.substringBefore('-'); val b = body.substringAfter('-')
                        if (a.isEmpty() || b.isEmpty() || a.length > 6 || b.length > 6 || a.any { Character.digit(it, 16) < 0 } || b.any { Character.digit(it, 16) < 0 }) return null
                        lo = a.toInt(16); hi = b.toInt(16)
                    } else {
                        if (body.length > 6 || body.any { Character.digit(it, 16) < 0 }) return null
                        lo = body.toInt(16); hi = lo
                    }
                } catch (e: NumberFormatException) { return null }
                if (lo > 0x10FFFF || lo > hi) { if (lo > hi && hi <= 0x10FFFF) return null; if (lo > 0x10FFFF) continue }
                out.add(lo); out.add(minOf(hi, 0x10FFFF))
            }
            return if (out.isEmpty()) null else out.toIntArray()
        }
    }
}
