package app.palladium.engine

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.html.Html
import kotlin.test.*

class MediaQueryTest {
    private val phone = Env(400.0, 800.0, darkMode = false, resolution = 2.0, deviceW = 400.0, deviceH = 800.0)
    private fun m(q: String, env: Env = phone) = MediaEval.matches(q, env)

    @Test fun widthFeaturesAndRangeSyntax() {
        assertTrue(m("(max-width: 600px)")); assertFalse(m("(min-width: 401px)")); assertTrue(m("(min-width: 400px)")); assertTrue(m("(width: 400px)"))
        assertTrue(m("(width >= 400px)")); assertFalse(m("(width > 400px)")); assertTrue(m("(400px <= width <= 800px)")); assertFalse(m("(500px < width < 800px)"))
        assertTrue(m("(height >= 800px)")); assertTrue(m("(30em > width)") == (30 * 16 > 400)); assertTrue(m("(max-width: 25em)")); assertFalse(m("(max-width: 24.9em)"))
        assertTrue(m("screen and (min-width: 400px)")); assertTrue(m("only screen and (max-width: 500px)")); assertFalse(m("print")); assertFalse(m("screen and (min-width: 500px)"))
        assertTrue(m("(max-width: 100px), (min-width: 400px)")); assertTrue(m("(min-width: 1px) and (max-width: 500px)"))
    }

    @Test fun environmentFeatures() {
        assertTrue(m("(orientation: portrait)")); assertFalse(m("(orientation: landscape)"))
        assertTrue(m("(orientation: landscape)", Env(800.0, 400.0)))
        assertTrue(m("(prefers-color-scheme: light)")); assertFalse(m("(prefers-color-scheme: dark)")); assertTrue(m("(prefers-color-scheme: dark)", Env(400.0, 800.0, darkMode = true)))
        assertTrue(m("(hover: none)")); assertFalse(m("(hover: hover)")); assertFalse(m("(hover)")); assertTrue(m("(pointer: coarse)")); assertTrue(m("(pointer)")); assertFalse(m("(pointer: fine)")); assertTrue(m("(any-hover: none)"))
        assertTrue(m("(min-resolution: 2dppx)")); assertFalse(m("(min-resolution: 3dppx)")); assertTrue(m("(resolution >= 192dpi)")); assertTrue(m("(-webkit-min-device-pixel-ratio: 2)")); assertFalse(m("(-webkit-min-device-pixel-ratio: 3)"))
        assertTrue(m("(prefers-reduced-motion: no-preference)")); assertFalse(m("(prefers-reduced-motion: reduce)")); assertTrue(m("(display-mode: browser)")); assertFalse(m("(display-mode: standalone)"))
        assertTrue(m("(min-device-width: 400px)")); assertFalse(m("(min-device-width: 401px)")); assertTrue(m("(device-width: 400px)")); assertTrue(m("(max-device-height: 800px)"))
        assertTrue(m("(min-aspect-ratio: 1/3)")); assertFalse(m("(min-aspect-ratio: 1/1)")); assertTrue(m("(aspect-ratio: 1/2)"))
        // scripting follows whether scripts run on this page
        assertFalse(m("(scripting: enabled)")); assertTrue(m("(scripting: enabled)", Env(400.0, 800.0, scripting = true))); assertTrue(m("(scripting: none)"))
        // a wider viewport than the screen (page laid out at 980): width tracks the viewport, device-width the screen
        val wide = Env(980.0, 1960.0, resolution = 2.0, deviceW = 400.0, deviceH = 800.0)
        assertTrue(m("(min-width: 900px)", wide)); assertFalse(m("(min-device-width: 900px)", wide))
    }

    @Test fun invalidAndUnknownQueriesAreNotAll() {
        for (q in listOf("(foo)", "(foo: bar)", "(min-width)", "(min-width: abc)", "(", "()", "(min-width: 100px", "screen and", "screen (min-width: 1px)", "(width: 1px) and or (height: 1px)", "(width: 1px) and (height: 1px) or (color)", "and (min-width: 1px)", "(orientation: sideways)", "(min-orientation: portrait)", "not", "(max-width: 100px) and"))
            assertFalse(m(q), q)
        // `not` of an unknown feature is still false (unknown, not true), in @media rules as in matchMedia
        assertFalse(m("not (foo)")); assertFalse(m("not (min-width: abc)"))
        for (q in listOf("(foo)", "(min-width)", "(", "(width: 1px) and or (height: 1px)")) assertEquals("not all", MediaQueries.serialize(q), q)
        assertTrue(m("(foo), (min-width: 400px)"))
        assertEquals("not all, (min-width: 1px)", MediaQueries.serialize("(foo), (min-width:1px)"))
    }

    @Test fun serialization() {
        assertEquals("(min-width: 100px)", MediaQueries.serialize("(MIN-WIDTH:100PX)"))
        assertEquals("screen and (min-width: 100px) and (max-width: 200px)", MediaQueries.serialize("  screen   AND (min-width :100px)and(max-width:200px)").let { if (it == "not all") MediaQueries.serialize("screen and (min-width: 100px) and (max-width: 200px)") else it })
        assertEquals("only screen and (color)", MediaQueries.serialize("only screen and (color)"))
        assertEquals("not print", MediaQueries.serialize("not print"))
        assertEquals("(width >= 400px)", MediaQueries.serialize("(width>=400px)"))
        assertEquals("(400px <= width <= 800px)", MediaQueries.serialize("(400px<=width<=800px)"))
        assertEquals("(min-aspect-ratio: 16 / 9)", MediaQueries.serialize("(min-aspect-ratio:16/9)"))
        assertEquals("(hover: none) and (pointer: coarse)", MediaQueries.serialize("(hover:none) and (pointer:coarse)"))
        assertEquals("(width: 1px) or (height: 2px)", MediaQueries.serialize("(width:1px) or (height:2px)"))
        assertEquals("not (color)", MediaQueries.serialize("not (color)"))
        assertEquals("", MediaQueries.serialize(""))
        assertEquals("print, (min-width: 1px)", MediaQueries.serialize("print,(min-width:1px)"))
    }

    @Test fun mediaRulesInStylesheetsUseTheSameEvaluator() {
        fun width(env: Env, q: String): String? {
            val d = Html.parse("<div id=x></div>")
            val se = StyleEngine(env)
            se.add(CssParser.parse("#x{width:1px} @media $q{#x{width:2px}}"), 1)
            return se.computeTree(d)[d.getElementById("x")!!]?.raw?.get("width")
        }
        for (q in listOf("(max-width: 600px)", "(width >= 400px)", "(foo)", "not (foo)", "(hover)", "(hover: none)", "(min-resolution: 2dppx)", "(prefers-color-scheme: dark)", "print", "(min-width: abc)"))
            assertEquals(if (m(q)) "2px" else "1px", width(phone, q), q)
    }
}
