package app.palladium.engine

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.html.Html
import kotlin.test.*

class CssTest {
    private val env = Env(800.0, 600.0)
    private fun styled(html: String, css: String = ""): Pair<Document, Map<Element, ComputedStyle>> {
        val d = Html.parse(html)
        val se = StyleEngine(env)
        se.add(CssParser.parse(css), 1)
        return d to se.computeTree(d)
    }
    private fun Document.q(id: String) = getElementById(id)!!

    @Test fun parseRules() {
        val s = CssParser.parse("a, b.c > d { color: red; margin: 0 auto !important } @media (min-width: 100px) { p { x: y } } /* c */ @font-face { font-family: X }")
        assertEquals(3, s.rules.size)
        val r = s.rules[0] as StyleRule
        assertEquals(2, r.selectors.size)
        assertTrue(r.decls[1].important)
    }
    @Test fun specificityAndCascade() {
        val (d, m) = styled("<p id=a class=b>x</p>", "p{color:red} .b{color:blue} #a{color:green} p{color:yellow}")
        assertEquals(Color.parse("green"), m[d.q("a")]!!.color)
    }
    @Test fun importantWins() {
        val (d, m) = styled("<p id=a style='color:red'>x</p>", "p{color:blue !important}")
        assertEquals(Color.parse("blue"), m[d.q("a")]!!.color)
    }
    @Test fun inheritance() {
        val (d, m) = styled("<div style='color:#123456;font-size:20px'><span id=a>x</span></div>")
        assertEquals(Color.parse("#123456"), m[d.q("a")]!!.color)
        assertEquals(20.0, m[d.q("a")]!!.fontSize)
    }
    @Test fun visibilityInherits() {
        val (d, m) = styled("<div style='visibility:hidden'><p id=a>x</p><p id=b style='visibility:visible'>y</p></div>")
        assertEquals("hidden", m[d.q("a")]!!.visibility)
        assertEquals("visible", m[d.q("b")]!!.visibility)
    }
    @Test fun emUnitsUseOwnFontSize() {
        val (d, m) = styled("<div style='font-size:20px'><p id=a style='font-size:2em;margin-left:1em'>x</p></div>")
        assertEquals(40.0, m[d.q("a")]!!.fontSize)
        assertEquals(40.0, m[d.q("a")]!!.marginLeft.resolve(0.0))
    }
    @Test fun shorthandsExpand() {
        val (d, m) = styled("<div id=a></div>", "div{margin:1px 2px 3px;padding:4px;border:2px solid red;border-radius:5px}")
        val s = m[d.q("a")]!!
        assertEquals(1.0, s.marginTop.resolve(0.0)); assertEquals(2.0, s.marginRight.resolve(0.0)); assertEquals(3.0, s.marginBottom.resolve(0.0)); assertEquals(2.0, s.marginLeft.resolve(0.0))
        assertEquals(2.0, s.borderTopWidth); assertEquals(Color.parse("red"), s.borderLeftColor)
        assertEquals(5.0, s.radii[0].first.resolve(0.0))
    }
    @Test fun varsAndCalc() {
        val (d, m) = styled("<div id=a></div>", ":root{--w: 30px} div{width: calc(var(--w) * 2 + 10%); height: var(--missing, 7px)}")
        val s = m[d.q("a")]!!
        assertEquals(60.0 + 20.0, s.width.resolve(200.0))
        assertEquals(7.0, s.height.resolve(0.0))
    }
    @Test fun mediaQueries() {
        val (d, m) = styled("<p id=a></p>", "@media (max-width: 500px){p{color:red}} @media (min-width: 500px) and (max-width:1000px){p{color:blue}}")
        assertEquals(Color.parse("blue"), m[d.q("a")]!!.color)
    }
    @Test fun selectors() {
        val (d, m) = styled("<ul><li id=a>1<li id=b class=x>2<li id=c>3</ul>", "li:nth-child(odd){color:red} li:not(.x):last-child{color:blue} ul>li+li.x{color:green}")
        assertEquals(Color.parse("red"), m[d.q("a")]!!.color)
        assertEquals(Color.parse("green"), m[d.q("b")]!!.color)
        assertEquals(Color.parse("blue"), m[d.q("c")]!!.color) // later rule wins over odd (same specificity? last-child more specific)
    }
    @Test fun uaDefaults() {
        val (d, m) = styled("<h1 id=a>t</h1><a id=b href=x>l</a><div hidden id=c></div>")
        assertEquals(32.0, m[d.q("a")]!!.fontSize); assertEquals(700, m[d.q("a")]!!.fontWeight)
        assertTrue("underline" in m[d.q("b")]!!.textDecorationLine)
        assertEquals("none", m[d.q("c")]!!.display)
    }
    @Test fun colors() {
        assertEquals(Color.argb(255, 255, 0, 0), Color.parse("rgb(255 0 0)"))
        assertEquals(Color.argb(128, 0, 0, 255), Color.parse("rgba(0,0,255,0.5)"))
        assertEquals(Color.argb(255, 0, 255, 0), Color.parse("hsl(120, 100%, 50%)"))
        assertEquals(Color.argb(255, 17, 34, 51), Color.parse("#123"))
    }
    @Test fun pseudoElements() {
        val d = Html.parse("<p id=a>x</p>")
        val se = StyleEngine(env); se.add(CssParser.parse("p::before{content:'>'; color:red}"), 1)
        val ps = se.compute(d.q("a"), null, "before")
        assertNotNull(ps); assertEquals("'>'", ps.content)
    }
    @Test fun gradient() {
        val (d, m) = styled("<div id=a></div>", "div{background: linear-gradient(to right, red 0%, blue 100%), #fff}")
        val s = m[d.q("a")]!!
        assertEquals(1, s.backgrounds.size)
        assertTrue((s.backgrounds[0].image as BgImage.Grad).g.stops.size == 2)
    }
    @Test fun garbageDoesNotThrow() {
        val r = java.util.Random(7)
        val frags = listOf("{", "}", "a", ".b", "#c", ":", ";", "color", "red", "@media", "(", ")", "'", "\"", "/*", "*/", "!important", ",", ">", "+", "~", "[", "]", "=", "var(", "calc(", "url(", " ")
        repeat(3000) { val sb = StringBuilder(); repeat(r.nextInt(40)) { sb.append(frags[r.nextInt(frags.size)]) }
            val d = Html.parse("<a class=b id=c>x</a>"); val se = StyleEngine(env); se.add(CssParser.parse(sb.toString()), 1); se.computeTree(d) }
    }
}
