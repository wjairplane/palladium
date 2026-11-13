package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

class TableTest {
    private fun lay(html: String, vw: Double = 800.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0} table{border-spacing:0} td{padding:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box
    private fun Box.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }
    private fun Box.absY(): Double { var y = 0.0; var b: Box? = this; while (b != null) { y += b.y; b.parent?.let { y += it.childOffsetY }; b = b.parent }; return y }

    @Test fun nestedTablesLayEachCellOutOnce() {
        // each level used to lay its cells out twice (once for the row height, once at it), so 12 levels made 2^12 layouts
        val depth = 12
        val t = lay("<table><tr><td>".repeat(depth) + "<span id=x>deep</span>" + "</td></tr></table>".repeat(depth) + "<table><tr><td id=a style='height:60px'>x</td><td id=b style='vertical-align:middle'>y</td></tr></table>")
        assertTrue(t.layout.nBlocks < 100, "block layouts: ${t.layout.nBlocks}")
        val b = t.box("b") as BlockBox
        assertEquals(60.0, b.h, 0.01); assertEquals((60 - 19.2) / 2, b.pt, 0.01, "middle: half the free height above the line")
        assertEquals(b.pt + b.lines[0].y + b.lines[0].baseline, b.baselineOffset!!, 0.01, "the baseline moves with the content")
    }
    @Test fun simpleTable() {
        val t = lay("<table id=t><tr><td id=a style='width:100px;height:20px'></td><td id=b style='width:50px'></td></tr><tr><td id=c style='height:30px'></td></tr></table>")
        assertEquals(100.0, t.box("a").w, 0.01); assertEquals(50.0, t.box("b").w, 0.01)
        assertEquals(100.0, t.box("b").absX(), 0.01)
        assertEquals(20.0, t.box("c").absY(), 0.01)
        assertEquals(50.0, t.box("t").h, 0.01)
        assertEquals(150.0, t.box("t").w, 0.01)
    }
    @Test fun autoWidthFromText() {
        val t = lay("<table><tr><td id=a>aaaa</td><td id=b>bb</td></tr></table>")
        assertEquals(32.0, t.box("a").w, 0.01); assertEquals(16.0, t.box("b").w, 0.01)
    }
    @Test fun fillsSpecifiedWidth() {
        val t = lay("<table id=t style='width:400px'><tr><td id=a>x</td><td id=b>y</td></tr></table>")
        assertEquals(400.0, t.box("t").w, 0.01)
        assertEquals(400.0, t.box("a").w + t.box("b").w, 0.01)
    }
    @Test fun colspan() {
        val t = lay("<table><tr><td id=a colspan=2 style='width:200px'></td></tr><tr><td id=b style='width:50px'></td><td id=c style='width:50px'></td></tr></table>")
        assertEquals(200.0, t.box("a").w, 0.01)
        assertEquals(100.0, t.box("b").w, 0.01)
    }
    @Test fun verticalAlignMiddle() {
        val t = lay("<table><tr><td style='height:100px'></td><td id=b style='vertical-align:middle'>x</td></tr></table>")
        val b = t.box("b")
        assertEquals(100.0, b.h, 0.01)
        assertTrue((b as BlockBox).lines.isNotEmpty())
    }
    @Test fun spacingAndBorders() {
        val t = lay("<table id=t style='border-spacing:5px'><tr><td id=a style='width:10px;height:10px'></td></tr></table>")
        assertEquals(20.0, t.box("t").w, 0.01); assertEquals(20.0, t.box("t").h, 0.01)
        assertEquals(5.0, t.box("a").absX(), 0.01)
    }
    @Test fun collapsedBordersDontCrash() {
        lay("<table style='border-collapse:collapse;border:2px solid'><tr><td style='border:1px solid'>a<td style='border:3px solid'>b</table>")
    }
    @Test fun nestedTableAndCaption() {
        val t = lay("<table><caption>cap</caption><tr><td><table id=n><tr><td>z</td></tr></table></td></tr></table>")
        assertNotNull(t.box("n"))
    }
}

class StyleCacheTest {
    @Test fun stylesAreReusedUntilAStyleRelevantChange() {
        val doc = app.palladium.engine.html.Html.parse("<p id=p class=a>text</p><p id=q>other</p>")
        val sheets = listOf(app.palladium.engine.css.CssParser.parse(".b { color: red }") to "")
        val cache = StyleCache(); val stats = LayoutStats()
        fun lay() = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = sheets, useEmbedded = false, styleCache = cache, stats = stats)
        val t1 = lay(); val t2 = lay()
        assertSame(t1.styles, t2.styles, "nothing changed: the same style pass"); assertEquals(1, stats.styled)
        doc.styleFeatures = app.palladium.engine.dom.StyleFeatures(setOf("b"), emptySet(), false, usesEmpty = false)
        (doc.getElementById("q")!!.children[0] as app.palladium.engine.dom.Text).data = "changed"; doc.mutated(doc.getElementById("q")!!.children[0])
        assertSame(t1.styles, lay().styles, "a text change keeps the styles when no sheet uses :empty")
        doc.getElementById("p")!!.setAttribute("class", "a b")
        val t4 = lay()
        assertNotSame(t1.styles, t4.styles); assertEquals(app.palladium.engine.css.Color.parse("red"), t4.styles[doc.getElementById("p")!!]!!.color)
        assertEquals(2, stats.styled)
    }
}

class IncrementalRestyleTest {
    private val css = """
        .on { color: red } .on .kid { color: blue } .a + .b { color: green } .a ~ .c { font-size: 30px }
        li:first-child { color: #010101 } li:last-child { color: #020202 } li:only-child { color: #030303 } li:nth-child(2n) { margin-top: 3px }
        li:nth-last-child(2) { padding-top: 4px } p:empty { height: 9px } .box:has(.flag) { color: #040404 } .box:has(.flag) .kid { color: #050505 }
        .box:has(.flag) + .after { color: #060606 } [data-x='1'] span { color: #070707 } input:checked + label { color: #080808 } input:checked ~ .far { color: #090909 }
        .hot { color: #0a0a0a; font-size: 11px } #ided span { color: #0b0b0b } li:first-child a { color: #0c0c0c } h2 + p { color: #0d0d0d }
    """
    @Test fun incrementalStylesEqualAFullPass() {
        val doc = app.palladium.engine.html.Html.parse("""<div id=top><ul id=ul><li id=l1>1</li><li id=l2>2</li><li id=l3>3</li></ul>
            <div id=box class=box><span class=kid>k</span><i id=deep><b id=f>f</b></i></div><div id=after class=after>x</div>
            <p id=p></p><div id=s1>a</div><div id=s2>b</div><div id=s3>c</div><input id=cb type=checkbox><label>l</label><i>gap</i><div id=far class=far>far</div><div id=dx><span>s</span></div>
            <div id=idbox><span>z</span></div><ol id=ol><li id=o1><a>a</a></li><li id=o2><a>b</a></li></ol><section id=sec><h2>h</h2><p id=sp>p</p></section></div>""")
        val sheets = listOf(app.palladium.engine.css.CssParser.parse(css) to "")
        val cache = StyleCache(); val stats = LayoutStats()
        fun lay() = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = sheets, useEmbedded = false, styleCache = cache, stats = stats)
        fun full() = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = sheets, useEmbedded = false)
        fun e(id: String) = doc.getElementById(id)!!
        val steps = listOf<Pair<String, () -> Unit>>(
            "class on ancestor" to { e("top").setAttribute("class", "on") },
            "sibling class" to { e("s1").setAttribute("class", "a"); e("s2").setAttribute("class", "b"); e("s3").setAttribute("class", "c") },
            "append li" to { e("ul").appendChild(doc.createElement("li")) },
            "remove first li" to { e("ul").removeChild(e("l1")) },
            "remove to one li" to { e("ul").removeChild(e("l2")); e("ul").removeChild(e("ul").children.filterIsInstance<app.palladium.engine.dom.Element>().last()) },
            "has flag" to { e("f").setAttribute("class", "flag") },
            "has flag gone" to { e("deep").removeChild(e("f")) },
            "has flag inserted deep" to { e("deep").appendChild(doc.createElement("em").also { it.setAttribute("class", "flag") }) },
            "text into empty p" to { e("p").appendChild(doc.createTextNode("t")) },
            "attribute selector" to { e("dx").setAttribute("data-x", "1") },
            "checked" to { e("cb").checked = true },
            "remove sibling a" to { e("top").removeChild(e("s1")) },
            "subject-only class, inherited by descendants" to { e("top").setAttribute("class", "on hot") },
            "inline style on an ancestor" to { e("top").setAttribute("style", "font-size: 20px; color: #0e0e0e") },
            "id change" to { e("idbox").setAttribute("id", "ided") },
            "first child of a list changes" to { e("ol").insertBefore(doc.createElement("li").also { it.appendChild(doc.createElement("a")) }, e("o1")) },
            "h2 + p loses its h2" to { e("sec").insertBefore(doc.createElement("div"), e("sp")) },
            "subject-only class removed" to { e("top").setAttribute("class", "on") },
        )
        lay()
        for ((what, f) in steps) {
            f()
            val inc = lay(); val ref = full()
            for ((el, cs) in ref.styles) assertEquals(cs.raw, inc.styles[el]?.raw, "$what: <${el.localName} id=${el.id}>")
            assertEquals(ref.styles.size, inc.styles.size, what)
        }
        assertTrue(stats.elementsStyled < stats.styled * 30L, "restyles were partial: ${stats.summary()}")
    }

    /** A sheet inserted among the others (as script loaders do) restyles only what its rules match, and the result equals a full pass. */
    @Test fun aSheetAddedInTheMiddleEqualsAFullPass() {
        val doc = app.palladium.engine.html.Html.parse("<div id=top class=list><p class=a>1</p><p class=b>2</p><span>3</span></div><ul><li>x</li><li class=b>y</li></ul>" + (1..100).joinToString("") { "<div class=filler><i>f</i></div>" })
        fun sheet(css: String) = app.palladium.engine.css.CssParser.parse(css) to ""
        val a = sheet(".a { color: red } li { margin-top: 2px }"); val c = sheet(".b { color: green } .a { font-size: 20px }")
        val b = sheet(".b { color: blue; padding-left: 3px } .list > * { margin-left: 4px } ul li + li { color: #010203 } .a::before { content: 'x' }")
        val cache = StyleCache(); val stats = LayoutStats()
        fun lay(sh: List<Pair<app.palladium.engine.css.Stylesheet, String>>) = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = sh, useEmbedded = false, styleCache = cache, stats = stats)
        lay(listOf(a, c))
        val before = stats.elementsStyled
        doc.getElementById("top")!!.setAttribute("data-y", "1")
        val inc = lay(listOf(a, b, c))
        val ref = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = listOf(a, b, c), useEmbedded = false)
        for ((el, cs) in ref.styles) assertEquals(cs.raw, inc.styles[el]?.raw, "<${el.localName} class=${el.className}>")
        assertEquals(ref.styles.size, inc.styles.size)
        assertTrue(stats.elementsStyled - before < 20, "restyled ${stats.elementsStyled - before} of ${ref.styles.size}")
    }

    /** A class no selector tests on an ancestor restyles the element alone, and its descendants only where its style changed. */
    @Test fun aSubjectOnlyClassOnTheRootRestylesLittle() {
        val doc = app.palladium.engine.html.Html.parse("<div id=top>" + (1..200).joinToString("") { "<p class=x$it><span>t</span></p>" } + "</div>")
        val sheets = listOf(app.palladium.engine.css.CssParser.parse(".mark.other { outline: 1px solid red } .x1 span { color: blue } li + li { color: red }") to "")
        val cache = StyleCache(); val stats = LayoutStats()
        fun lay() = Pipeline.layout(doc, 400.0, 600.0, FixedMeasurer, extraSheets = sheets, useEmbedded = false, styleCache = cache, stats = stats)
        lay()
        val before = stats.elementsStyled
        doc.body!!.setAttribute("class", "mark")
        val t = lay()
        assertEquals(1L, stats.elementsStyled - before, stats.summary())
        assertEquals(app.palladium.engine.css.Color.parse("blue"), t.styles[doc.body!!.descendants().first { it.localName == "span" }]!!.color)
        doc.getElementById("top")!!.insertBefore(doc.createElement("p"), doc.getElementById("top")!!.children[0])
        lay()
        // `li + li` looks at siblings: the later siblings are matched again, but not their subtrees
        assertTrue(stats.elementsStyled - before - 1 in 200..205, "a sibling inserted at the start restyled ${stats.elementsStyled - before - 1}: ${stats.summary()}")
    }
}
