package app.palladium.engine.css

import app.palladium.engine.dom.Element

object UserAgent {
    val CSS = """
html, address, blockquote, body, center, dialog, div, figure, figcaption, footer, form, header, hr, legend, listing, main, p, plaintext, pre, search, xmp, article, aside, nav, section, hgroup, details, summary, fieldset, optgroup, option, dd, dl, dt, menu, dir, ul, ol, li, h1, h2, h3, h4, h5, h6, noscript { display: block }
head, link, meta, script, style, title, base, template, area, datalist, param, rp, noembed, noframes, [hidden], dialog:not([open]) { display: none }
html { color: canvastext; background-color: canvas; }
body { margin: 8px }
li { display: list-item }
summary { display: block }
details > summary:first-of-type { display: list-item }
p, dl, menu, ul, ol, pre, listing, xmp, blockquote, figure, fieldset { margin-block-start: 1em; margin-block-end: 1em }
blockquote, figure { margin-left: 40px; margin-right: 40px }
center { text-align: -webkit-center }
dialog[data-pd-modal] { position: fixed; top: 0; bottom: 0 }
dialog { position: absolute; left: 0; right: 0; width: fit-content; height: fit-content; margin: auto; border: solid; padding: 1em; background: canvas; color: canvastext }
h1 { font-size: 2em; margin-top: 0.67em; margin-bottom: 0.67em; font-weight: bold }
h2 { font-size: 1.5em; margin-top: 0.83em; margin-bottom: 0.83em; font-weight: bold }
h3 { font-size: 1.17em; margin-top: 1em; margin-bottom: 1em; font-weight: bold }
h4 { font-size: 1em; margin-top: 1.33em; margin-bottom: 1.33em; font-weight: bold }
h5 { font-size: 0.83em; margin-top: 1.67em; margin-bottom: 1.67em; font-weight: bold }
h6 { font-size: 0.67em; margin-top: 2.33em; margin-bottom: 2.33em; font-weight: bold }
article h1, aside h1, nav h1, section h1 { font-size: 1.5em; margin-top: 0.83em; margin-bottom: 0.83em }
dd { margin-left: 40px }
ul, ol, dir, menu { padding-left: 40px }
ul { list-style-type: disc }
ol { list-style-type: decimal }
ul ul, ol ul { list-style-type: circle }
ul ul ul, ol ul ul, ul ol ul, ol ol ul { list-style-type: square }
ol ol { list-style-type: decimal }
ul ul, ul ol, ol ul, ol ol { margin-top: 0; margin-bottom: 0 }
pre, listing, xmp, plaintext, code, kbd, samp, tt { font-family: monospace }
pre, listing, xmp, plaintext { white-space: pre }
textarea { white-space: pre-wrap }
b, strong, th { font-weight: bold }
i, cite, em, var, dfn, address { font-style: italic }
u, ins { text-decoration: underline }
s, strike, del { text-decoration: line-through }
small { font-size: smaller }
big { font-size: larger }
sub { vertical-align: sub; font-size: smaller }
sup { vertical-align: super; font-size: smaller }
mark { background: yellow; color: black }
abbr[title], acronym[title] { text-decoration: underline dotted }
q::before { content: open-quote } q::after { content: close-quote }
a:link, a:any-link { color: #0000ee; text-decoration: underline; cursor: pointer }
a:visited { color: #551a8b }
a:active { color: #ff0000 }
area:any-link { cursor: pointer }
hr { color: gray; border-style: inset; border-width: 1px; margin: 0.5em auto; overflow: hidden }
img { display: inline-block }
iframe { border: 2px inset; display: inline-block }
audio:not([controls]) { display: none }
video { object-fit: contain }
table { display: table; border-collapse: separate; border-spacing: 2px; border-color: gray; box-sizing: border-box; text-indent: initial }
caption { display: table-caption; text-align: center }
colgroup { display: table-column-group }
col { display: table-column }
thead { display: table-header-group; vertical-align: middle }
tbody { display: table-row-group; vertical-align: middle }
tfoot { display: table-footer-group; vertical-align: middle }
tr { display: table-row; vertical-align: inherit }
td, th { display: table-cell; vertical-align: inherit; padding: 1px }
th { text-align: -internal-center }
table[border] { border-style: outset }
input, textarea, select, button { margin: 0; font: -webkit-small-control; letter-spacing: normal; word-spacing: normal; text-transform: none; text-indent: 0; text-shadow: none; display: inline-block; text-align: start }
input, textarea, select, button { font-family: sans-serif; font-size: 13.3333px; color: fieldtext }
input, textarea { background-color: field; border: 2px inset; padding: 1px 2px; cursor: text }
input[type=checkbox], input[type=radio] { width: 13px; height: 13px; margin: 3px 3px 3px 4px; padding: 0; border: none; background: none; cursor: default }
input[type=hidden] { display: none }
input[type=button], input[type=submit], input[type=reset], input[type=image], button { background-color: buttonface; border: 2px outset buttonborder; padding: 1px 6px; text-align: center; cursor: default; color: buttontext }
select { background-color: field; border: 1px solid gray; border-radius: 0; cursor: default }
textarea { display: inline-block; overflow: auto; resize: both; vertical-align: text-bottom }
input[type=range] { width: 129px; height: 16px; border: none; background: none }
input[type=color] { width: 50px; height: 27px; border: 1px solid gray; padding: 1px 2px }
input[type=file] { border: none; background: none }
progress { display: inline-block; width: 160px; height: 16px; vertical-align: -0.2em }
meter { display: inline-block; width: 80px; height: 16px; vertical-align: -0.2em }
fieldset { border: 2px groove gray; padding: 0.35em 0.75em 0.625em; margin-left: 2px; margin-right: 2px; min-inline-size: min-content }
legend { padding-left: 2px; padding-right: 2px }
ruby { display: ruby } rt { display: ruby-text }
slot { display: contents }
marquee { display: inline-block; text-align: initial }
svg:not(:root) { overflow: hidden }
svg { display: inline }
br { display: inline }
wbr { display: inline }
:focus { outline: auto 1px -webkit-focus-ring-color }
input:focus, textarea:focus, select:focus, button:focus { outline-offset: 0 }
::placeholder { color: darkgray }
""".trimIndent()

    /** Extra rules applied in quirks mode (documents without a standards doctype). */
    val quirksSheet: Stylesheet by lazy { CssParser.parse("table { white-space: normal; line-height: normal; font-weight: normal; font-size: medium; font-variant: normal; font-style: normal; text-align: start } body { margin: 8px } img { vertical-align: baseline }") }

    val sheet: Stylesheet by lazy {
        // `buttonborder`/`-webkit-focus-ring-color` aren't named colours; patch to concrete values.
        CssParser.parse(CSS.replace("buttonborder", "#767676").replace("-webkit-focus-ring-color", "#4d90fe").replace("font: -webkit-small-control;", ""))
    }
}

/** Maps legacy presentational HTML attributes to CSS declarations (author-level, zero specificity). */
object PresentationalHints {
    private val HINT_ATTRS = setOf("align", "background", "bgcolor", "border", "cellpadding", "cellspacing", "clear", "color", "cols", "dir", "face", "frame", "height", "hidden", "hspace", "leftmargin", "nowrap", "rows", "size", "text", "topmargin", "type", "valign", "vspace", "width")
    fun declarations(e: Element): List<Declaration> {
        if (e.attrs.isEmpty()) return emptyList()
        // most elements carry only class, id, href and the like: nothing to map (cells look at their table's attributes instead)
        if (!e.isHtml("td", "th")) { var any = false; for (k in e.attrs.keys) if (k in HINT_ATTRS) { any = true; break }; if (!any) return emptyList() }
        val out = ArrayList<Declaration>()
        fun d(p: String, v: String) { out.add(Declaration(p, v, false)) }
        fun dim(v: String): String? { val t = v.trim(); return if (t.endsWith("%")) t.toDoubleFast()?.let { "${t}" } ?: (t.dropLast(1).toDoubleFast()?.let { t }) else t.toDoubleFast()?.let { "${t}px" } ?: t.takeWhile { it in '0'..'9' }.takeIf { it.isNotEmpty() }?.let { "${it}px" } }
        e.getAttribute("width")?.let { w -> if (e.isHtml("img", "table", "td", "th", "col", "colgroup", "canvas", "video", "iframe", "embed", "object", "svg", "input", "hr")) dim(w)?.let { d("width", it) } }
        e.getAttribute("height")?.let { h -> if (e.isHtml("img", "table", "td", "th", "tr", "canvas", "video", "iframe", "embed", "object", "svg", "input")) dim(h)?.let { d("height", it) } }
        e.getAttribute("bgcolor")?.let { c -> legacyColor(c)?.let { d("background-color", it) } }
        e.getAttribute("background")?.let { d("background-image", "url(\"$it\")") }
        if (e.isHtml("body")) {
            e.getAttribute("text")?.let { c -> legacyColor(c)?.let { d("color", it) } }
            e.getAttribute("leftmargin")?.let { m -> m.toIntOrNull()?.let { d("margin-left", "${it}px") } }
            e.getAttribute("topmargin")?.let { m -> m.toIntOrNull()?.let { d("margin-top", "${it}px") } }
        }
        if (e.isHtml("font")) {
            e.getAttribute("color")?.let { c -> legacyColor(c)?.let { d("color", it) } }
            e.getAttribute("face")?.let { d("font-family", it) }
            e.getAttribute("size")?.let { s ->
                val n = s.trim().let { if (it.startsWith("+")) 3 + (it.drop(1).toIntOrNull() ?: 0) else if (it.startsWith("-")) 3 - (it.drop(1).toIntOrNull() ?: 0) else it.toIntOrNull() ?: 3 }.coerceIn(1, 7)
                d("font-size", listOf("x-small", "x-small", "small", "medium", "large", "x-large", "xx-large", "xxx-large")[n])
            }
        }
        e.getAttribute("align")?.let { a ->
            val l = a.lowercase()
            when {
                e.isHtml("table") && (l == "left" || l == "right") -> d("float", l)
                e.isHtml("table") && l == "center" -> { d("margin-left", "auto"); d("margin-right", "auto") }
                e.isHtml("img", "object", "embed", "iframe") && (l == "left" || l == "right") -> d("float", l)
                e.isHtml("img") && (l == "top" || l == "middle" || l == "bottom") -> d("vertical-align", if (l == "middle") "middle" else l)
                e.isHtml("div", "p", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "tr", "tbody", "thead", "tfoot", "caption", "col", "colgroup", "hr", "legend") -> {
                    if (e.isHtml("hr")) { if (l == "left") { d("margin-left", "0") } else if (l == "right") d("margin-right", "0") }
                    else d("text-align", if (l == "center") "-webkit-center" else if (l == "middle") "-webkit-center" else l)
                }
            }
        }
        e.getAttribute("valign")?.let { v -> if (e.isHtml("td", "th", "tr", "tbody", "thead", "tfoot", "col", "colgroup")) d("vertical-align", v.lowercase()) }
        if (e.isHtml("table")) {
            e.getAttribute("border")?.let { b ->
                val w = b.trim().toIntOrNull() ?: 1
                if (w > 0) { for (s in Shorthands.SIDES) { d("border-$s-width", "${w}px"); d("border-$s-style", "outset"); d("border-$s-color", "gray") } }
            }
            e.getAttribute("cellspacing")?.toIntOrNull()?.let { d("border-spacing", "${it}px") }
            e.getAttribute("cellpadding")?.toIntOrNull()?.let { cp ->
                // applied via descendants by StyleEngine (needs ancestor lookup); see cellPadding()
            }
            e.getAttribute("frame")?.let { }
        }
        if (e.isHtml("td", "th")) {
            if (e.hasAttribute("nowrap")) d("white-space", "nowrap")
            val table = generateSequence(e.parent as? Element) { it.parent as? Element }.firstOrNull { it.isHtml("table") }
            table?.getAttribute("cellpadding")?.trim()?.toIntOrNull()?.let { d("padding", "${it}px") }
            table?.getAttribute("border")?.trim()?.toIntOrNull()?.let { if (it > 0) { d("border-width", "1px"); d("border-style", "inset"); d("border-color", "gray") } }
        }
        if (e.isHtml("img", "object", "embed", "iframe")) {
            e.getAttribute("hspace")?.toIntOrNull()?.let { d("margin-left", "${it}px"); d("margin-right", "${it}px") }
            e.getAttribute("vspace")?.toIntOrNull()?.let { d("margin-top", "${it}px"); d("margin-bottom", "${it}px") }
            if (e.isHtml("img", "iframe")) e.getAttribute("border")?.toIntOrNull()?.let { if (it > 0) { d("border-width", "${it}px"); d("border-style", "solid") } }
        }
        if (e.isHtml("ol", "ul", "li") ) e.getAttribute("type")?.let { t ->
            val m = mapOf("1" to "decimal", "a" to "lower-alpha", "A" to "upper-alpha", "i" to "lower-roman", "I" to "upper-roman", "disc" to "disc", "circle" to "circle", "square" to "square")
            m[t]?.let { d("list-style-type", it) }
        }
        if (e.isHtml("br")) e.getAttribute("clear")?.let { d("clear", it.lowercase().let { c -> if (c == "all") "both" else c }) }
        if (e.isHtml("center")) {}
        if (e.hasAttribute("hidden") && !e.isHtml("input")) {}
        e.getAttribute("dir")?.lowercase()?.let { if (it == "rtl" || it == "ltr") d("direction", it) }
        if (e.isHtml("input", "textarea")) {
            e.getAttribute("size")?.toIntOrNull()?.let { if (e.isHtml("input") && (e.getAttribute("type") ?: "text") in setOf("text", "search", "tel", "url", "email", "password", "")) d("width", "${(it * 7.6 + 6).toInt()}px") }
            if (e.isHtml("textarea")) {
                e.getAttribute("cols")?.toIntOrNull()?.let { d("width", "${(it * 7.6 + 8).toInt()}px") }
                e.getAttribute("rows")?.toIntOrNull()?.let { d("height", "${(it * 15 + 6)}px") }
            }
        }
        return out
    }

    fun legacyColor(v: String): String? {
        val t = v.trim()
        if (t.isEmpty()) return null
        Color.parse(t)?.let { return t }
        val h = t.removePrefix("#").filter { it.isLetterOrDigit() }.map { if (it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F') it else '0' }.joinToString("")
        if (h.isEmpty()) return null
        val padded = if (h.length % 3 != 0) h.padEnd((h.length + 2) / 3 * 3, '0') else h
        val n = padded.length / 3
        val comps = (0..2).map { padded.substring(it * n, (it + 1) * n) }.map { c -> val c2 = if (c.length > 2) c.takeLast(c.length).let { x -> x.substring(x.length - 2.coerceAtMost(x.length)).let { y -> if (x.length > 8) x.substring(0, 2) else x.takeLast(2) } } else c; c2.padStart(2, '0') }
        return "#" + comps.joinToString("")
    }
}
