package app.palladium.engine

import app.palladium.engine.css.*
import app.palladium.engine.font.*
import app.palladium.engine.font.FontFaceDef.Style
import kotlin.test.*

class FontFaceCssTest {
    private fun faces(css: String): List<FontFaceDef> {
        val out = ArrayList<FontFaceDef>()
        fun walk(rs: List<Rule>) { for (r in rs) when (r) { is FontFaceRule -> FontFaceDef.parse(r)?.let { out.add(it) }; is MediaRule -> walk(r.rules); else -> {} } }
        walk(CssParser.parse(css).rules)
        out.forEachIndexed { i, f -> f.order = i }
        return out
    }

    @Test fun descriptors() {
        val f = faces("""@font-face { font-family: "Nyt Cheltenham"; src: url(a.woff2) format("woff2"), url('a.woff') format("woff"); font-weight: 700; font-style: italic;
            font-stretch: 75%; font-display: swap; unicode-range: U+0000-00FF, U+0131, U+4??; }""").single()
        assertEquals("Nyt Cheltenham", f.family)
        assertEquals(2, f.sources.size); assertEquals("a.woff2", f.sources[0].url); assertEquals("woff", f.sources[1].format)
        assertEquals(700.0, f.weightMin); assertEquals(Style.ITALIC, f.style); assertEquals(75.0, f.stretchMin); assertEquals("swap", f.display)
        assertTrue(f.covers(0x41)); assertTrue(f.covers(0x131)); assertTrue(f.covers(0x4FF)); assertFalse(f.covers(0x100)); assertFalse(f.covers(0x500))
    }

    @Test fun rangesAndKeywords() {
        val f = faces("@font-face{font-family:V;src:url(v.woff2) format('woff2-variations');font-weight:100 900;font-stretch:50% 200%;font-style:oblique 0deg 12deg}").single()
        assertEquals(100.0, f.weightMin); assertEquals(900.0, f.weightMax); assertEquals(50.0, f.stretchMin); assertEquals(200.0, f.stretchMax)
        assertEquals(Style.OBLIQUE, f.style); assertEquals(12.0, f.obliqueMax)
        assertEquals(700.0, faces("@font-face{font-family:B;src:url(b.ttf);font-weight:bold}").single().weightMin)
        assertEquals(75.0, FontFaceDef.stretchPercent("condensed"))
    }

    @Test fun invalidInputIsIgnored() {
        assertTrue(faces("@font-face{src:url(a.ttf)}").isEmpty())                          // no family
        assertTrue(faces("@font-face{font-family:A}").isEmpty())                           // no src
        assertTrue(faces("@font-face{font-family:serif;src:url(a.ttf)}").isEmpty())        // generic keyword
        val f = faces("@font-face{font-family:A;src:url(a.ttf);font-weight:heavy;unicode-range:U+5-1;font-display:later}").single()
        assertEquals(400.0, f.weightMin); assertTrue(f.fullRange); assertEquals("auto", f.display)
        assertNull(FontFaceDef.parseUnicodeRange("U+12G"))
        assertNull(FontFaceDef.parseUnicodeRange("U+1?2"))
        assertContentEquals(intArrayOf(0x20, 0x7F, 0x26, 0x26), FontFaceDef.parseUnicodeRange("u+20-7f, U+26"))
    }

    @Test fun sourceHints() {
        val s = FontFaceDef.parseSrc("local(Helvetica Neue), local('Foo'), url(a.eot) format(\"embedded-opentype\"), url(b.woff2) format(woff2) tech(variations), url(c.woff2) tech(color-COLRv1), url(d.ttf)")
        assertEquals("Helvetica Neue", s[0].local); assertEquals("Foo", s[1].local)
        assertEquals(listOf(true, true, false, true, false, true), s.map { it.supported })
    }

    @Test fun matchingWeightOrder() {
        val fs = listOf(300, 400, 500, 700, 900).map { w -> faces("@font-face{font-family:F;src:url(f$w.ttf);font-weight:$w}").single() }
        fun pick(w: Double, italic: Boolean = false, st: Double = 100.0) = FontMatcher.best(fs, w, italic, st).single().weightMin.toInt()
        assertEquals(400, pick(400.0)); assertEquals(500, pick(500.0)); assertEquals(700, pick(600.0)); assertEquals(700, pick(700.0))
        assertEquals(300, pick(200.0)); assertEquals(900, pick(1000.0)); assertEquals(900, pick(800.0))
        // 450: 500 first (between 450 and 500), 400 before heavier
        assertEquals(500, pick(450.0))
        val only = fs.filter { it.weightMin == 300.0 || it.weightMin == 700.0 }
        assertEquals(300, FontMatcher.best(only, 450.0, false, 100.0).single().weightMin.toInt())   // nothing in 450..500: lighter first
        assertEquals(700, FontMatcher.best(only, 600.0, false, 100.0).single().weightMin.toInt())
        assertEquals(300, FontMatcher.best(only, 350.0, false, 100.0).single().weightMin.toInt())
    }

    @Test fun matchingStyleStretchAndRanges() {
        val fs = faces("""
            @font-face{font-family:F;src:url(n.ttf);font-style:normal}
            @font-face{font-family:F;src:url(i.ttf);font-style:italic}
            @font-face{font-family:F;src:url(v.ttf);font-weight:100 900;font-style:oblique 10deg}
            @font-face{font-family:G;src:url(c.ttf);font-stretch:75%}
            @font-face{font-family:G;src:url(w.ttf);font-stretch:125%}""")
        val f = fs.filter { it.family == "F" }; val g = fs.filter { it.family == "G" }
        assertEquals("i.ttf", FontMatcher.best(f, 400.0, true, 100.0).single().sources[0].url)
        assertEquals("n.ttf", FontMatcher.best(f, 400.0, false, 100.0).single().sources[0].url)
        assertEquals("v.ttf", FontMatcher.best(f.filter { it.style != FontFaceDef.Style.ITALIC }, 400.0, true, 100.0).single().sources[0].url)
        assertEquals("c.ttf", FontMatcher.best(g, 400.0, false, 80.0).single().sources[0].url)
        assertEquals("w.ttf", FontMatcher.best(g, 400.0, false, 110.0).single().sources[0].url)
        assertEquals("c.ttf", FontMatcher.best(g, 400.0, false, 100.0).single().sources[0].url)   // wanted <= 100: narrower first
    }

    @Test fun unicodeRangeFacesFormOneCompositeFace() {
        val fs = faces("""
            @font-face{font-family:S;src:url(latin.woff2);unicode-range:U+0-FF}
            @font-face{font-family:S;src:url(ext.woff2);unicode-range:U+100-17F}
            @font-face{font-family:S;src:url(bold.woff2);font-weight:700;unicode-range:U+0-FF}""")
        val b = FontMatcher.best(fs, 400.0, false, 100.0)
        assertEquals(listOf("latin.woff2", "ext.woff2"), b.map { it.sources[0].url })
        assertEquals(listOf("bold.woff2"), FontMatcher.best(fs, 700.0, false, 100.0).map { it.sources[0].url })
    }

    @Test fun fontSpecCarriesStretchAndVariations() {
        val r = app.palladium.engine.layout.Pipeline.layoutHtml("<p style='font-stretch:75%;font-variation-settings:\"wght\" 650'>x<span>y</span></p>")
        val p = r.doc.getElementsByTagName("span").first()
        val spec = app.palladium.engine.layout.fontOf(r.styles[p]!!)
        assertEquals(75.0, spec.stretch); assertEquals("\"wght\" 650", spec.variations)
    }
}
