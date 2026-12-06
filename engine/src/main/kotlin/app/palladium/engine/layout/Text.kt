package app.palladium.engine.layout

import app.palladium.engine.css.ComputedStyle

/**
 * The style's font. Layout asks for it per word and line, and the result keys the measurers' caches: one shared instance per
 * distinct font (interned), remembered on the style while its font properties stay the same, so lookups compare by identity.
 */
fun fontOf(s: ComputedStyle): FontSpec {
    val italic = s.fontStyle == "italic" || s.fontStyle.startsWith("oblique"); val smallCaps = s.fontVariant == "small-caps"
    val stretch = if (s.fontStretch == "normal") 100.0 else app.palladium.engine.font.FontFaceDef.stretchPercent(s.fontStretch)
    s.fontMemo?.let { if (s.fontMemoFamilies === s.fontFamily && it.size == s.fontSize && it.weight == s.fontWeight && it.italic == italic && it.smallCaps == smallCaps && it.stretch == stretch && it.variations == (if (s.fontVariation == "normal") "" else s.fontVariation)) return it }
    val f = FontSpec(s.fontFamily, s.fontSize, s.fontWeight, italic, smallCaps, stretch, if (s.fontVariation == "normal") "" else s.fontVariation)
    if (internedFonts.size > 4000) internedFonts.clear()
    val shared = internedFonts.putIfAbsent(f, f) ?: f
    s.fontMemo = shared; s.fontMemoFamilies = s.fontFamily
    return shared
}
private val internedFonts = java.util.concurrent.ConcurrentHashMap<FontSpec, FontSpec>()

object TextUtil {
    fun transform(t: String, mode: String): String = when (mode) {
        "uppercase" -> t.uppercase()
        "lowercase" -> t.lowercase()
        "capitalize" -> { val sb = StringBuilder(); var prevLetter = false; for (c in t) { sb.append(if (!prevLetter && c.isLetter()) c.titlecaseChar() else c); prevLetter = c.isLetterOrDigit() || c == '\'' }; sb.toString() }
        else -> t
    }

    fun preservesSpaces(ws: String) = ws == "pre" || ws == "pre-wrap" || ws == "break-spaces"
    fun preservesNewlines(ws: String) = ws == "pre" || ws == "pre-wrap" || ws == "pre-line" || ws == "break-spaces"
    fun wraps(ws: String) = ws != "nowrap" && ws != "pre"

    /** A breakable word piece: text plus whether a break opportunity exists *after* it, and trailing-space handling. */
    class Piece(val text: String, val breakAfter: Boolean, val isSpace: Boolean = false, val isNewline: Boolean = false, val isTab: Boolean = false)

    private fun isCjk(c: Int) = c in 0x2E80..0x9FFF || c in 0xAC00..0xD7AF || c in 0xF900..0xFAFF || c in 0xFF00..0xFFEF || c in 0x20000..0x2FFFF || c in 0x3040..0x30FF
    private fun noBreakBefore(c: Int) = c in "、。，．：；！？）」』】〕〉》ー々ぁぃぅぇぉっゃゅょゎ".map { it.code }

    private class Cached(val text: String, val ws: String, val wordBreak: String, val overflowWrap: String, val pieces: List<Piece>)
    /** A direct-mapped cache: every layout of a page splits the same texts again (the lists are never changed, so threads may share them). */
    private val cache = arrayOfNulls<Cached>(4096)
    fun clearCache() { java.util.Arrays.fill(cache, null) }

    /** Split into pieces honoring white-space mode. Collapsible spaces become single " " pieces. */
    fun pieces(text: String, ws: String, wordBreak: String, overflowWrap: String): List<Piece> {
        if (text.length > 2000) return split(text, ws, wordBreak, overflowWrap)
        val slot = ((text.hashCode() * 31 + ws.hashCode()) * 31 + wordBreak.hashCode()) * 31 + overflowWrap.hashCode()
        val i = (slot xor (slot ushr 15)) and 4095
        val c = cache[i]
        if (c != null && c.text == text && c.ws == ws && c.wordBreak == wordBreak && c.overflowWrap == overflowWrap) return c.pieces
        val r = split(text, ws, wordBreak, overflowWrap)
        cache[i] = Cached(text, ws, wordBreak, overflowWrap, r)
        return r
    }

    private fun split(text: String, ws: String, wordBreak: String, overflowWrap: String): List<Piece> {
        val out = ArrayList<Piece>()
        val preserveSp = preservesSpaces(ws); val preserveNl = preservesNewlines(ws); val wrap = wraps(ws)
        val sb = StringBuilder()
        fun flush(breakAfter: Boolean) { if (sb.isNotEmpty()) { out.add(Piece(sb.toString(), breakAfter)); sb.clear() } }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\n' && preserveNl -> { flush(false); out.add(Piece("\n", true, isNewline = true)); i++ }
                c == '\t' && preserveSp -> { flush(false); out.add(Piece("\t", wrap, isSpace = true, isTab = true)); i++ }
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' -> {
                    if (preserveSp) { flush(false); out.add(Piece(" ", wrap, isSpace = true)); i++ }
                    else {
                        flush(wrap)
                        // collapse run
                        var j = i; while (j < text.length && (text[j] == ' ' || text[j] == '\t' || text[j] == '\n' || text[j] == '\r' || text[j] == '\u000c')) j++
                        // note: caller handles trimming across boundaries
                        out.add(Piece(" ", wrap, isSpace = true)); i = j
                    }
                }
                c == '​' -> { flush(wrap); i++ }
                c == '-' && wrap && wordBreak != "keep-all" && i > 0 && text[i - 1].isLetterOrDigit() && i + 1 < text.length && text[i + 1].isLetterOrDigit() -> { sb.append(c); flush(true); i++ }
                c == '­' -> { flush(wrap); i++ }
                else -> {
                    val cp = text.codePointAt(i); val n = Character.charCount(cp)
                    if (wrap && (wordBreak == "break-all" || (isCjk(cp) && wordBreak != "keep-all"))) {
                        flush(true)
                        sb.appendCodePoint(cp)
                        val next = if (i + n < text.length) text.codePointAt(i + n) else 0
                        // keep closing punctuation attached
                        if (next != 0 && !noBreakBefore(next)) flush(true)
                    } else sb.appendCodePoint(cp)
                    i += n
                }
            }
        }
        flush(false)
        return out
    }
}
