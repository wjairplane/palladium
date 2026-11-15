package app.palladium.engine

import app.palladium.engine.css.Color
import app.palladium.engine.layout.*
import kotlin.test.*

/** A rule whose subject is only `:is(...)`/`:where(...)` is filed under its alternatives' keys instead of being tried on every element: same cascade as before. */
class IsSubjectIndexTest {
    private fun bgs(css: String, body: String): Map<String, Int> {
        val t = Pipeline.layoutHtml("<!doctype html><style>$css</style>$body", 400.0)
        return listOf("a", "b", "c", "d", "e", "f").mapNotNull { id -> t.doc.getElementById(id)?.let { id to t.styles[it]!!.backgroundColor } }.toMap()
    }
    private val red = Color.parse("#ff0000")!!; private val blue = Color.parse("#0000ff")!!; private val none = Color.parse("transparent")!!

    @Test fun matchesByClassIdAndTagAlternatives() {
        val m = bgs(":is(.k, #b, section){background:#f00}", "<div id=a class=k></div><div id=b></div><section id=c></section><div id=d></div>")
        assertEquals(mapOf("a" to red, "b" to red, "c" to red, "d" to none), m)
    }
    @Test fun anElementWithTwoOfTheKeysAndWhereKeepsSpecificity() {
        val m = bgs(":where(.k, .j){background:#f00} .k.j{background:#00f} :is(.k, .j){color:#f00}", "<div id=a class='k j'></div>")
        assertEquals(blue, m["a"])   // `:where` is 0 specificity; the plain rule wins whatever the order
    }
    @Test fun descendantAlternativesAndANestedIsStillMatch() {
        val m = bgs("div :is(.k .j, p){background:#f00} :is(:is(.x), .y){background:#00f}", "<div><p id=a></p><span class=k><i id=b class=j></i></span><i id=c></i></div><u id=d class=x></u><u id=e class=y></u>")
        assertEquals(mapOf("a" to red, "b" to red, "c" to none, "d" to blue, "e" to blue), m)
    }
}
