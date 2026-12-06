package app.palladium.engine

import app.palladium.engine.css.Color
import app.palladium.engine.layout.*
import kotlin.test.*

/** `light-dark(a, b)` (CSS Color 5): MDN's colors are `light-dark(...)` tokens behind `@supports (color: light-dark(red, red))`; without it the dropdown panels had no background. */
class LightDarkTest {
    private fun bg(css: String, body: String): Int {
        val t = Pipeline.layoutHtml("<!doctype html><style>$css</style>$body", 400.0)
        return t.styles[t.doc.getElementById("x")!!]!!.backgroundColor
    }
    private val red = Color.parse("#ff0000")!!; private val blue = Color.parse("#0000ff")!!

    @Test fun lightByDefault() = assertEquals(red, bg("#x{background-color:light-dark(#f00,#00f)}", "<div id=x></div>"))
    @Test fun throughACustomPropertyAndNested() {
        assertEquals(red, bg(":root{--c:light-dark(var(--r),var(--b));--r:#f00;--b:#00f}#x{background-color:var(--c)}", "<div id=x></div>"))
        assertEquals(blue, bg("#x{background-color:light-dark(light-dark(#00f,#f00),#f00)}", "<div id=x></div>"))
    }
    @Test fun followsTheElementsOwnAndInheritedColorScheme() {
        val css = "#d{color-scheme:dark}#x{background-color:light-dark(#f00,#00f)}"
        assertEquals(blue, bg(css, "<div id=d><div id=x></div></div>"))              // inherited from a dark parent
        assertEquals(blue, bg("#x{color-scheme:only dark;background-color:light-dark(#f00,#00f)}", "<div id=x></div>"))
        assertEquals(red, bg("#d{color-scheme:light dark}#x{background-color:light-dark(#f00,#00f)}", "<div id=d><div id=x></div></div>"))   // both: the user's preference (light here)
    }
}
