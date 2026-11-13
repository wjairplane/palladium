package app.palladium.engine.css

/**
 * Syntax check and canonical text of media queries, shared by `@media` evaluation ([MediaEval]) and `matchMedia`.
 * A query that doesn't parse, or names an unknown feature or a bad value, is "not all" (never matches, also not under `not`).
 */
object MediaQueries {
    private enum class Kind { LENGTH, RATIO, INT, RESOLUTION, NUMBER }
    private val RANGE = mapOf(
        "width" to Kind.LENGTH, "height" to Kind.LENGTH, "device-width" to Kind.LENGTH, "device-height" to Kind.LENGTH,
        "aspect-ratio" to Kind.RATIO, "device-aspect-ratio" to Kind.RATIO,
        "color" to Kind.INT, "color-index" to Kind.INT, "monochrome" to Kind.INT, "resolution" to Kind.RESOLUTION,
    )
    private val LEGACY = setOf("-webkit-device-pixel-ratio", "-webkit-min-device-pixel-ratio", "-webkit-max-device-pixel-ratio", "-moz-device-pixel-ratio", "min--moz-device-pixel-ratio", "max--moz-device-pixel-ratio")
    private val DISCRETE = mapOf(
        "orientation" to setOf("portrait", "landscape"), "prefers-color-scheme" to setOf("light", "dark"),
        "prefers-reduced-motion" to setOf("no-preference", "reduce"), "prefers-contrast" to setOf("no-preference", "more", "less", "custom"),
        "prefers-reduced-transparency" to setOf("no-preference", "reduce"), "prefers-reduced-data" to setOf("no-preference", "reduce"),
        "hover" to setOf("none", "hover"), "any-hover" to setOf("none", "hover"), "pointer" to setOf("none", "coarse", "fine"), "any-pointer" to setOf("none", "coarse", "fine"),
        "display-mode" to setOf("fullscreen", "standalone", "minimal-ui", "browser", "picture-in-picture", "window-controls-overlay"),
        "update" to setOf("none", "slow", "fast"), "scan" to setOf("interlace", "progressive"), "grid" to setOf("0", "1"),
        "overflow-block" to setOf("none", "scroll", "paged"), "overflow-inline" to setOf("none", "scroll"),
        "color-gamut" to setOf("srgb", "p3", "rec2020"), "dynamic-range" to setOf("standard", "high"), "video-dynamic-range" to setOf("standard", "high"),
        "forced-colors" to setOf("none", "active"), "inverted-colors" to setOf("none", "inverted"), "scripting" to setOf("none", "initial-only", "enabled"),
    )
    private val NUM = Regex("^(\\d+\\.?\\d*|\\.\\d+)$")
    private val LEN = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)(px|em|rem|ex|ch|vw|vh|vmin|vmax|cm|mm|q|in|pt|pc)?$")
    private val RES = Regex("^(\\d+\\.?\\d*|\\.\\d+)(dppx|x|dpi|dpcm)$")
    private val RATIO = Regex("^(\\d+\\.?\\d*|\\.\\d+)(\\s*/\\s*(\\d+\\.?\\d*|\\.\\d+))?$")
    private val MATH_FN = Regex("^(calc|min|max|clamp)\\(.*\\)$")
    private val OPS = Regex("\\s*(<=|>=|<|>|=)\\s*")

    /** Canonical text of a whole query list; each invalid query becomes "not all". */
    fun serialize(list: String): String {
        if (list.isBlank()) return ""
        return TopLevel.splitComma(list).joinToString(", ") { item(it.trim()) ?: "not all" }
    }

    /** Canonical text of one query, or null if it is invalid. */
    fun item(q0: String): String? {
        var s = Scan.collapseWs(q0.trim().lowercase())
        if (s.isEmpty()) return null
        if (s.startsWith("(") || s.startsWith("not (")) return cond(s, true)
        var prefix = ""
        if (s.startsWith("not ")) { prefix = "not "; s = s.substring(4) } else if (s.startsWith("only ")) { prefix = "only "; s = s.substring(5) }
        var te = 0; if (s.isNotEmpty() && s[0] in 'a'..'z') { te = 1; while (te < s.length && (s[te] in 'a'..'z' || s[te] in '0'..'9' || s[te] == '_' || s[te] == '-')) te++ }
        val type = if (te > 0) s.substring(0, te) else return null
        if (type in setOf("and", "or", "not", "only")) return null
        s = s.substring(type.length)
        if (s.isNotEmpty() && !s.startsWith(" ")) return null
        s = s.trim()
        if (s.isEmpty()) return prefix + type
        if (!s.startsWith("and ")) return null
        return prefix + type + " and " + (cond(s.substring(4).trim(), false) ?: return null)
    }

    /** A chain of parenthesised conditions joined by one kind of `and`/`or`, or a single `not (...)`. */
    private fun cond(s: String, level4: Boolean): String? {
        val parts = ArrayList<String>(); var op: String? = null; var i = 0; var neg = false
        while (true) {
            neg = false
            if (s.startsWith("not ", i)) { if (!level4 || parts.isNotEmpty()) return null; neg = true; i += 4 }
            if (i >= s.length || s[i] != '(') return null
            var d = 0; var j = i
            while (j < s.length) { if (s[j] == '(') d++ else if (s[j] == ')') { d--; if (d == 0) break }; j++ }
            if (j >= s.length) return null
            val inner = s.substring(i + 1, j).trim()
            val t = (if (inner.startsWith("(") || inner.startsWith("not ")) cond(inner, true) else feature(inner)) ?: return null
            parts.add((if (neg) "not " else "") + "($t)")
            i = j + 1
            if (i >= s.length) break
            if (neg || s[i] != ' ') return null
            val o = if (s.startsWith(" and ", i)) "and" else if (s.startsWith(" or ", i)) "or" else return null
            if (op != null && op != o) return null
            if (o == "or" && !level4) return null
            op = o; i += o.length + 2
        }
        return parts.joinToString(" ${op ?: ""} ").replace("  ", " ")
    }

    private fun feature(c: String): String? {
        if (c.isEmpty()) return null
        if (c.contains('<') || c.contains('>') || (c.contains('=') && !c.contains(':'))) return range(c)
        val colon = c.indexOf(':')
        if (colon < 0) return if (c in RANGE || c in DISCRETE || c in LEGACY) c else null
        val name = c.substring(0, colon).trim(); val value = c.substring(colon + 1).trim()
        if (value.isEmpty()) return null
        if (name in LEGACY) return if (NUM.matches(value)) "$name: $value" else null
        val base = name.removePrefix("min-").removePrefix("max-")
        val kind = RANGE[base]
        if (kind != null) return value(kind, value)?.let { "$name: $it" }
        // min-/max- only make sense on range features
        return if (DISCRETE[name]?.contains(value) == true) "$name: $value" else null
    }

    private fun range(c: String): String? {
        val vals = c.split(OPS).map { it.trim() }
        val ops = OPS.findAll(c).map { it.groupValues[1] }.toList()
        if (vals.any { it.isEmpty() } || ops.size !in 1..2) return null
        if (ops.size == 2) {
            val ok = (ops.all { it == "<" || it == "<=" }) || (ops.all { it == ">" || it == ">=" })
            val kind = RANGE[vals[1]] ?: return null
            if (!ok || value(kind, vals[0]) == null || value(kind, vals[2]) == null) return null
            return "${value(kind, vals[0])} ${ops[0]} ${vals[1]} ${ops[1]} ${value(kind, vals[2])}"
        }
        val (fi, vi) = if (vals[0] in RANGE) 0 to 1 else if (vals[1] in RANGE) 1 to 0 else return null
        val v = value(RANGE.getValue(vals[fi]), vals[vi]) ?: return null
        return if (fi == 0) "${vals[0]} ${ops[0]} $v" else "$v ${ops[0]} ${vals[1]}"
    }

    private fun value(kind: Kind, v: String): String? = when (kind) {
        Kind.LENGTH -> if (LEN.matches(v) || MATH_FN.matches(v)) v else null
        Kind.RATIO -> RATIO.find(v)?.let { m -> m.groupValues[1] + (if (m.groupValues[3].isNotEmpty()) " / " + m.groupValues[3] else "") }
        Kind.INT -> if (v.isNotEmpty() && v.all { it in '0'..'9' }) v else null
        Kind.RESOLUTION -> if (RES.matches(v) || v == "infinite" || NUM.matches(v)) v else null
        Kind.NUMBER -> if (NUM.matches(v)) v else null
    }
}
