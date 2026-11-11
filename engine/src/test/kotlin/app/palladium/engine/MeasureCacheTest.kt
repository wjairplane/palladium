package app.palladium.engine

import app.palladium.engine.css.ComputedStyle
import app.palladium.engine.layout.*
import kotlin.test.*

class MeasureCacheTest {
    @Test fun widthsAreKeptPerFontAndText() {
        var calls = 0
        val c = MeasureCache({ t, f -> calls++; t.length * f.size * (if (f.weight >= 700) 0.6 else 0.5) }, { f -> doubleArrayOf(f.size * 0.8, f.size * 0.2) })
        val regular = FontSpec(listOf("serif"), 16.0, 400, false)
        val bold = FontSpec(listOf("serif"), 16.0, 700, false)
        assertEquals(32.0, c.width("word", regular)); assertEquals(32.0, c.width("word", regular)); assertEquals(1, calls)
        assertEquals(38.4, c.width("word", bold), 1e-9, "another font is measured, not taken from the first one's table"); assertEquals(2, calls)
        assertEquals(32.0, c.width("word", FontSpec(listOf("serif"), 16.0, 400, false)), "an equal font shares the table"); assertEquals(2, calls)
        assertEquals(40.0, c.width("words", FontSpec(listOf("serif"), 16.0, 400, false))); assertEquals(3, calls)
        assertEquals(12.8, c.metrics(regular)[0], 1e-9)
    }

    @Test fun fontOfFollowsStyleChanges() {
        val s = ComputedStyle(); s.fontFamily = listOf("serif"); s.fontSize = 16.0
        val a = fontOf(s)
        assertSame(a, fontOf(s))
        s.fontWeight = 700
        val b = fontOf(s); assertEquals(700, b.weight); assertNotSame(a, b)
        s.fontFamily = listOf("monospace"); assertEquals(listOf("monospace"), fontOf(s).families)
        val t = ComputedStyle(); t.fontFamily = listOf("monospace"); t.fontSize = 16.0; t.fontWeight = 700
        assertSame(fontOf(s), fontOf(t), "equal fonts are one instance")
    }
}
