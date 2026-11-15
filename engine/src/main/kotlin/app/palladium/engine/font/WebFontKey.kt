package app.palladium.engine.font

/**
 * How a web font reaches a platform: the first family of the [app.palladium.engine.layout.FontSpec] handed to the platform's
 * measurer and Gfx is a key naming a font registered with `TextMeasurer.registerFont` ([id]), the variation-axis values to apply
 * ([axes], for variable fonts) and whether to synthesize bold and italic. Platform measure caches are keyed by the whole spec, so
 * the same font in another instance (axes, synthetic style) never shares widths. Page-independent text only: nothing here
 * references a page.
 */
class WebFontKey(val id: Long, val axes: List<Pair<String, Double>>, val fakeBold: Boolean, val fakeItalic: Boolean) {
    fun encode(): String = buildString {
        append(PREFIX).append(id).append('|')
        axes.forEachIndexed { i, (t, v) -> if (i > 0) append(','); append(t).append('=').append(if (v == Math.rint(v)) v.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, v)) }
        append('|'); if (fakeBold) append('b'); if (fakeItalic) append('i')
    }
    /** The axes as a `font-variation-settings` string (`'wght' 650, 'wdth' 100`), "" for none. */
    fun variationSettings(): String = axes.joinToString(", ") { (t, v) -> "'$t' $v" }

    companion object {
        const val PREFIX = "\u0000web:"
        fun isKey(family: String) = family.startsWith(PREFIX)
        /** Parses a family produced by [encode]; null for any other family name. */
        fun parse(family: String): WebFontKey? {
            if (!isKey(family)) return null
            val p = family.substring(PREFIX.length).split('|')
            if (p.size != 3) return null
            val id = p[0].toLongOrNull() ?: return null
            val axes = if (p[1].isEmpty()) emptyList() else p[1].split(',').mapNotNull { a -> val t = a.substringBefore('='); val v = a.substringAfter('=', "").toDoubleOrNull(); if (t.length == 4 && v != null) t to v else null }
            return WebFontKey(id, axes, 'b' in p[2], 'i' in p[2])
        }
    }
}
