package app.palladium.engine

import app.palladium.engine.paint.*
import kotlin.test.*

/** Parsed SVG attribute values are kept by their text: the same result as parsing each time, a path of one's own per use, bounded tables. */
class SvgCacheTest {
    @Test fun pathMatchesParsePathAndIsNotShared() {
        val d = "M10 10 L20 10 L20 20 Z m5 5 h10 v-4 c1 2 3 4 5 6 S1 2 3 4 q1 1 2 2 t3 3 a5 5 0 1 1 10 0"
        val a = SvgCache.path(d); val b = SvgCache.path(d)
        assertSame(a, b)
        assertEquals(SvgPainter.parsePath(d).ops, a.copy().ops)
        val c1 = a.copy(); c1.evenOdd = true
        assertFalse(a.copy().evenOdd)   // a use that sets the fill rule does not change what the next one gets
        assertEquals(4, a.bounds.size); assertTrue(a.bounds[0] <= 10.0 && a.bounds[2] >= 20.0)
    }

    @Test fun numbersAndTransforms() {
        assertContentEquals(doubleArrayOf(0.0, 0.0, 24.0, 24.5), SvgCache.numbers(" 0,0 24 24.5 "))
        assertContentEquals(doubleArrayOf(1.0, 2.0), SvgCache.numbers("1 x 2"))   // what is not a number is left out, as before
        assertEquals(listOf("translate", "rotate"), SvgCache.transform("translate(1 2) rotate(30, 5, 5)").map { it.first })
        assertContentEquals(doubleArrayOf(30.0, 5.0, 5.0), SvgCache.transform("translate(1 2) rotate(30, 5, 5)")[1].second)
        assertEquals("red", SvgCache.style("fill: red; stroke:none")["fill"])
    }

    @Test fun tablesStayBounded() {
        repeat(10_000) { SvgCache.path("M0 0 L$it 1") }
        repeat(10) { SvgCache.path("M0 0 " + "L1 1 ".repeat(30_000)) }   // 150k characters: parsed, not kept
        SvgCache.path("M0 0 L1 1")   // still works after the tables were emptied
        SvgCache.clear()
    }
}
