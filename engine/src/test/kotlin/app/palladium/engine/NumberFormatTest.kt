package app.palladium.engine

import app.palladium.engine.js.JSNumber
import app.palladium.engine.js.ShortestDigits
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** Number-to-string must not depend on the JVM's Double.toString (not shortest before JDK 19, different again on Android). */
class NumberFormatTest {
    /** Slow reference: the fewest digits for which the p-digit decimal just below or just above the exact value reads back as d (the closer
     *  of the two if both do, the even one on a tie). Both neighbours are tried because at a power of two the closest one can lie outside the gap. */
    private fun reference(d: Double): Pair<String, Int> {
        val exact = BigDecimal(d)
        for (p in 1..17) {
            val lo = exact.round(MathContext(p, RoundingMode.FLOOR)); val hi = exact.round(MathContext(p, RoundingMode.CEILING))
            val loOk = lo.toDouble() == d; val hiOk = hi.toDouble() == d
            val bd = when {
                loOk && hiOk -> { val c = exact.subtract(lo).compareTo(hi.subtract(exact)); if (c < 0) lo else if (c > 0) hi else if (lo.unscaledValue().testBit(0)) hi else lo }
                loOk -> lo
                hiOk -> hi
                else -> continue
            }
            val digits = bd.unscaledValue().toString().trimEnd('0').ifEmpty { "0" }
            return digits to (bd.precision() - bd.scale())
        }
        fail("no round-tripping decimal for $d")
    }

    private fun check(d: Double) {
        if (d.isNaN() || d.isInfinite() || d <= 0.0) return
        val got = ShortestDigits.of(d); val want = reference(d)
        assertEquals(want, got, "digits of $d (${java.lang.Double.doubleToLongBits(d)})")
        val s = JSNumber.toString(d)
        assertEquals(d, s.toDouble(), "round trip of $s")
        assertEquals(s, JSNumber.toString(-d).removePrefix("-"), "sign of $s")
    }

    @Test fun randomBitPatternsAreShortestAndRoundTrip() {
        val rnd = Random(20261113); var n = 0
        while (n < 300_000) { val d = java.lang.Double.longBitsToDouble(rnd.nextLong() and Long.MAX_VALUE); if (d.isFinite() && d > 0) { check(d); n++ } }
    }

    @Test fun randomDoublesInUsualRanges() {
        val rnd = Random(7)
        repeat(200_000) {
            check(rnd.nextDouble()); check(rnd.nextDouble() * 1e6); check(rnd.nextInt(1_000_000) / 7.0); check(rnd.nextInt(100_000) / 100.0)
            check(rnd.nextInt(100_000) * 1.1); check(((rnd.nextLong() ushr (1 + rnd.nextInt(63))).toDouble()) + 0.5)
        }
    }

    @Test fun shortDecimalsKeepTheirDigits() {
        val rnd = Random(3)
        repeat(100_000) {
            val digits = 1 + rnd.nextInt(15); val m = (rnd.nextLong() ushr 1) % Math.pow(10.0, digits.toDouble()).toLong() + 1; val e = rnd.nextInt(60) - 30
            val text = "${m}e$e"; val d = text.toDouble()
            check(d)
            val s = JSNumber.toString(d)
            assertEquals(d, s.toDouble(), text)
            assert(ShortestDigits.of(d).first.length <= m.toString().trimEnd('0').length.coerceAtLeast(1)) { "$text printed as $s" }
        }
    }

    @Test fun powersOfTwoAndTenAcrossTheWholeRange() {
        for (e in -1074..1023) check(Math.scalb(1.0, e))
        for (e in -1074..1023) check(Math.nextUp(Math.scalb(1.0, e))); for (e in -1073..1023) check(Math.nextDown(Math.scalb(1.0, e)))
        for (e in -323..308) { val d = "1e$e".toDouble(); check(d); check(Math.nextUp(d)); check(Math.nextDown(d)); assertEquals(d, JSNumber.toString(d).toDouble()) }
        check(Double.MIN_VALUE); check(Double.MAX_VALUE); check(java.lang.Double.MIN_NORMAL)
    }

    @Test fun knownStrings() {
        val cases = mapOf(
            5e-324 to "5e-324", Double.MAX_VALUE to "1.7976931348623157e+308", 0.1 + 0.2 to "0.30000000000000004", 1e21 to "1e+21", 1e-7 to "1e-7", 0.000001 to "0.000001",
            123456789012345680000.0 to "123456789012345680000", 1e23 to "1e+23" /* 9.999999999999999e22 is the same double */, 4.35 to "4.35", 2.0 to "2", 0.002 to "0.002",
            Math.scalb(1.0, -44) to "5.684341886080802e-14", 100.0 to "100", 1.5 to "1.5", 1e300 to "1e+300", 4.35 * 100 to "434.99999999999994", 0.5 to "0.5",
            18446744065119617025.0 to "18446744065119617000", 2e-3 to "0.002", 1.2345678901234567e-5 to "0.000012345678901234568", 1e-6 to "0.000001", 123e-20 to "1.23e-18",
        )
        for ((d, s) in cases) assertEquals(s, JSNumber.toString(d), "$d")
        assertEquals("-0.1", JSNumber.toString(-0.1)); assertEquals("0", JSNumber.toString(-0.0)); assertEquals("NaN", JSNumber.toString(Double.NaN))
    }
}
