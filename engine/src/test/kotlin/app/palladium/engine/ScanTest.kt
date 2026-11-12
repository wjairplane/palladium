package app.palladium.engine

import app.palladium.engine.css.Scan
import app.palladium.engine.css.calls
import kotlin.test.*

/** The scanners that replaced regexes give what the regexes gave. */
class ScanTest {
    private val samples = listOf("", " ", "a", "a b", "  a  b  ", "a\tb\nc", "a,b c", ",a,,b,", "1.5 2", "-1.5deg", "10rad", "x", "a   b", "12px 3.5em\n", "!important", "red !important", "red ! IMPORTANT  ", "red!important;", "important", "a ! b")

    @Test fun splitWs() { val r = Regex("\\s+"); for (s in samples) assertEquals(s.split(r), Scan.splitWs(s), "'$s'") }
    @Test fun splitWsComma() { val r = Regex("[\\s,]+"); for (s in samples) assertEquals(s.split(r), Scan.splitWsComma(s), "'$s'") }
    @Test fun words() { val r = Regex("\\s+"); for (s in samples) assertEquals(s.trim().split(r).filter { it.isNotEmpty() }, Scan.words(s), "'$s'") }
    @Test fun collapseWs() { val r = Regex("\\s+"); for (s in samples) assertEquals(s.replace(r, " "), Scan.collapseWs(s), "'$s'") }
    @Test fun leadingNumber() { val r = Regex("^[0-9.]+"); for (s in samples + listOf("24px", ".5", "1.2.3x")) assertEquals(r.find(s)?.value, Scan.leadingNumber(s), "'$s'") }
    @Test fun angle() { val r = Regex("^-?[0-9.]+(deg|grad|rad|turn)$"); for (s in samples + listOf("45deg", "-0.5turn", "5degx", "deg", "-deg", "1e3deg")) assertEquals(r.matches(s), Scan.isAngle(s), "'$s'") }
    @Test fun int() { val r = Regex("^-?\\d+$"); for (s in samples + listOf("12", "-3", "-", "3.5")) assertEquals(r.matches(s), Scan.isInt(s), "'$s'") }
    @Test fun important() {
        val r = Regex("!\\s*important\\s*$", RegexOption.IGNORE_CASE)
        for (s in samples) assertEquals(r.find(s)?.range?.first ?: -1, Scan.importantAt(s), "'$s'")
    }
    @Test fun kebab() { val r = Regex("[A-Z]"); for (s in listOf("", "color", "backgroundColor", "borderTopLeftRadius", "WebkitX", "a1B2")) assertEquals(s.replace(r) { "-" + it.value.lowercase() }, Scan.kebab(s), s) }
    @Test fun calls() {
        val re = Regex("([a-zA-Z0-9]+)\\(([^)]*(?:\\([^)]*\\)[^)]*)*)\\)")
        for (s in listOf("translate(10px, 20px) rotate(45deg)", "matrix(1,0,0,1,0,0)", "none", "translate(1px")) {
            assertEquals(re.findAll(s).map { it.groupValues[1] to it.groupValues[2] }.toList(), Scan.calls(s).map { it.name to it.args }, s)
        }
        assertEquals(listOf("a" to "b(c)", "d" to ""), Scan.calls("a(b(c)) d()").map { it.name to it.args })
        assertEquals(listOf("scale" to "calc(1 + 2)"), Scan.calls("scale(calc(1 + 2))").map { it.name to it.args })   // the regex lost the last parenthesis here
        assertEquals(listOf("blur" to "2px", "drop-shadow" to "0 0 4px rgb(0 0 0)"), Scan.calls("blur(2px) drop-shadow(0 0 4px rgb(0 0 0))", dash = true).map { it.name to it.args })
    }
    @Test fun parseFloatLikeTheSpec() {
        fun f(s: String) = app.palladium.engine.js.Builtins.parseFloat(s)
        assertEquals(1.5, f("1.5abc")); assertEquals(5.0, f("5.")); assertEquals(0.5, f(".5e0x")); assertEquals(100.0, f("1e2")); assertEquals(1.0, f("1e")); assertEquals(-3.0, f("  -3")); assertTrue(f(".").isNaN()); assertTrue(f("abc").isNaN()); assertTrue(f("").isNaN()); assertTrue(f("-").isNaN())
        assertEquals(Double.NEGATIVE_INFINITY, f("-Infinityx")); assertEquals(Double.POSITIVE_INFINITY, f("Infinity")); assertEquals(1000.0, f("1e+3")); assertEquals(-0.5, f("-.5"))
    }
}
