package app.palladium.engine.js

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.math.*

object NumberBuiltins {
    fun install(r: Realm) = with(r) {
        val P = numberProto
        val N = ctor("Number", 1, P) { _, a, nt ->
            val v = if (a.isEmpty()) 0.0 else { val n = JS.toNumeric(a[0]); if (n is BigInteger) n.toDouble() else n as Double }
            if (nt != null) JSBoxed(protoFromCtor(nt, numberProto), v) else v
        }
        N.defineData("MAX_SAFE_INTEGER", 9007199254740991.0, 0); N.defineData("MIN_SAFE_INTEGER", -9007199254740991.0, 0)
        N.defineData("MAX_VALUE", Double.MAX_VALUE, 0); N.defineData("MIN_VALUE", java.lang.Double.MIN_VALUE, 0)
        N.defineData("EPSILON", Math.ulp(1.0), 0); N.defineData("NaN", Double.NaN, 0)
        N.defineData("POSITIVE_INFINITY", Double.POSITIVE_INFINITY, 0); N.defineData("NEGATIVE_INFINITY", Double.NEGATIVE_INFINITY, 0)
        method(N, "isFinite", 1) { _, a, _ -> val v = a.arg(0); v is Double && v.isFinite() }
        method(N, "isNaN", 1) { _, a, _ -> val v = a.arg(0); v is Double && v.isNaN() }
        method(N, "isInteger", 1) { _, a, _ -> val v = a.arg(0); v is Double && v.isFinite() && v == floor(v) }
        method(N, "isSafeInteger", 1) { _, a, _ -> val v = a.arg(0); v is Double && v.isFinite() && v == floor(v) && abs(v) <= 9007199254740991.0 }
        N.defineData("parseFloat", global.getOwnData("parseFloat"), PWC); N.defineData("parseInt", global.getOwnData("parseInt"), PWC)
        fun num(t: Any?, m: String): Double = t as? Double ?: (t as? JSBoxed)?.value as? Double ?: throw typeError("Number.prototype.$m requires that 'this' be a Number")
        method(P, "toString", 1) { t, a, _ -> val d = num(t, "toString"); val radix = if (a.arg(0) === Undefined) 10 else JS.toIntegerOrInfinity(a.arg(0)).toInt(); if (radix < 2 || radix > 36) throw rangeError("toString() radix argument must be between 2 and 36"); JSNumber.toRadix(d, radix) }
        method(P, "toLocaleString", 0) { t, a, _ -> IntlBuiltins.formatNumber(num(t, "toLocaleString"), a.arg(0), a.arg(1)) }
        method(P, "valueOf", 0) { t, _, _ -> num(t, "valueOf") }
        method(P, "toFixed", 1) { t, a, _ ->
            val d = num(t, "toFixed"); val f = JS.toIntegerOrInfinity(a.arg(0)); if (f < 0 || f > 100) throw rangeError("toFixed() digits argument must be between 0 and 100")
            if (!d.isFinite()) JSNumber.toString(d) else if (abs(d) >= 1e21) JSNumber.toString(d)
            else (if (d < 0) "-" else "") + BigDecimal(abs(d)).setScale(f.toInt(), RoundingMode.HALF_UP).toPlainString()   // exact value, ties away from zero; "-0.00" keeps its sign as in the spec
        }
        method(P, "toPrecision", 1) { t, a, _ ->
            val d = num(t, "toPrecision"); if (a.arg(0) === Undefined) return@method JSNumber.toString(d)
            val p = JS.toIntegerOrInfinity(a.arg(0)); if (!d.isFinite()) return@method JSNumber.toString(d)
            if (p < 1 || p > 100) throw rangeError("toPrecision() argument must be between 1 and 100")
            if (d == 0.0) return@method if (p == 1.0) "0" else "0." + "0".repeat(p.toInt() - 1)
            val bd = BigDecimal(abs(d)).round(java.math.MathContext(p.toInt(), RoundingMode.HALF_UP))
            val e = bd.precision() - bd.scale() - 1
            val sign = if (d < 0) "-" else ""
            if (e < -6 || e >= p) {
                val digits = bd.unscaledValue().toString().padEnd(p.toInt(), '0').take(p.toInt())
                sign + digits[0] + (if (p > 1) "." + digits.substring(1) else "") + "e" + (if (e >= 0) "+" else "-") + abs(e)
            } else sign + bd.setScale(maxOf(0, p.toInt() - e - 1), RoundingMode.HALF_UP).toPlainString()
        }
        method(P, "toExponential", 1) { t, a, _ ->
            val d = num(t, "toExponential"); val fv = a.arg(0); val f = JS.toIntegerOrInfinity(fv)
            if (!d.isFinite()) return@method JSNumber.toString(d)
            if (f < 0 || f > 100) throw rangeError("toExponential() argument must be between 0 and 100")
            val sign = if (d < 0) "-" else ""
            val x = abs(d)
            val (digits, e) = if (x == 0.0) ("0".repeat(if (fv === Undefined) 1 else f.toInt() + 1) to 0) else if (fv === Undefined) {
                val s = JSNumber.toString(x); val bd = BigDecimal(s); val unscaled = bd.unscaledValue().toString().trimEnd('0').ifEmpty { "0" }; unscaled to (bd.precision() - bd.scale() - 1)
            } else { val bd = BigDecimal(x).round(java.math.MathContext(f.toInt() + 1, RoundingMode.HALF_UP)); bd.unscaledValue().toString().padEnd(f.toInt() + 1, '0').take(f.toInt() + 1) to (bd.precision() - bd.scale() - 1) }
            sign + digits[0] + (if (digits.length > 1) "." + digits.substring(1) else "") + "e" + (if (e >= 0) "+" else "-") + abs(e)
        }

        // ---- Math
        val M = JSObject(objectProto); global.defineData("Math", M, PWC); M.defineData(symToStringTag, "Math", PC)
        for ((n, v) in listOf("E" to E, "LN10" to ln(10.0), "LN2" to ln(2.0), "LOG10E" to log10(E), "LOG2E" to 1 / ln(2.0), "PI" to PI, "SQRT1_2" to sqrt(0.5), "SQRT2" to sqrt(2.0))) M.defineData(n, v, 0)
        fun m1(n: String, f: (Double) -> Double) = method(M, n, 1) { _, a, _ -> f(JS.toNumber(a.arg(0))) }
        m1("abs") { abs(it) }; m1("acos") { acos(it) }; m1("acosh") { acosh(it) }; m1("asin") { asin(it) }; m1("asinh") { if (it == 0.0) it else asinh(it) }; m1("atan") { atan(it) }; m1("atanh") { atanh(it) }
        m1("cbrt") { Math.cbrt(it) }; m1("ceil") { ceil(it) }; m1("cos") { cos(it) }; m1("cosh") { cosh(it) }; m1("exp") { exp(it) }; m1("expm1") { expm1(it) }; m1("floor") { floor(it) }
        m1("fround") { it.toFloat().toDouble() }; m1("f16round") { Half.toDouble(Half.fromDouble(it)) }; m1("log") { ln(it) }; m1("log1p") { ln1p(it) }; m1("log10") { log10(it) }; m1("log2") { log2(it) }; m1("sign") { if (it.isNaN() || it == 0.0) it else sign(it) }
        m1("sin") { sin(it) }; m1("sinh") { sinh(it) }; m1("sqrt") { sqrt(it) }; m1("tan") { tan(it) }; m1("tanh") { tanh(it) }; m1("trunc") { truncate(it) }
        m1("round") { if (it.isNaN() || it.isInfinite() || it == 0.0) it else { val f = floor(it); val r = if (it - f >= 0.5) f + 1 else f; if (r == 0.0 && it < 0) -0.0 else r } }   // not floor(x + 0.5): that rounds 0.49999999999999994 up
        m1("clz32") { Integer.numberOfLeadingZeros(JS.toInt32(it)).toDouble() }
        method(M, "atan2", 2) { _, a, _ -> atan2(JS.toNumber(a.arg(0)), JS.toNumber(a.arg(1))) }
        method(M, "pow", 2) { _, a, _ -> Ops.arith(Op.EXP, JS.toNumber(a.arg(0)), JS.toNumber(a.arg(1))) }
        method(M, "imul", 2) { _, a, _ -> (JS.toInt32(a.arg(0)) * JS.toInt32(a.arg(1))).toDouble() }
        method(M, "max", 2) { _, a, _ -> var m = Double.NEGATIVE_INFINITY; var nan = false; for (v in a) { val d = JS.toNumber(v); if (d.isNaN()) nan = true else if (d > m || (d == 0.0 && m == 0.0 && 1 / m < 0)) m = d }; if (nan) Double.NaN else m }
        method(M, "min", 2) { _, a, _ -> var m = Double.POSITIVE_INFINITY; var nan = false; for (v in a) { val d = JS.toNumber(v); if (d.isNaN()) nan = true else if (d < m || (d == 0.0 && m == 0.0 && 1 / d < 0)) m = d }; if (nan) Double.NaN else m }
        method(M, "sumPrecise", 1) { _, a, _ ->
            val src = a.arg(0); if (JS.isNullish(src)) throw typeError("${JS.toStringSafe(src)} is not iterable")
            var sum = java.math.BigDecimal.ZERO; var posInf = false; var negInf = false; var nan = false; var count = 0; var allNegZero = true
            vm.iterate(src) { v ->
                if (v !is Double) throw typeError("Math.sumPrecise: ${JS.toStringSafe(v)} is not a number")
                count++
                if (v.isNaN()) nan = true else if (v == Double.POSITIVE_INFINITY) posInf = true else if (v == Double.NEGATIVE_INFINITY) negInf = true
                else { if (!(v == 0.0 && 1 / v < 0)) allNegZero = false; sum = sum.add(java.math.BigDecimal(v)) }
                if (v != 0.0 || 1 / v > 0) allNegZero = allNegZero && (v.isNaN() || v.isInfinite()).not() && false
                true
            }
            if (nan || (posInf && negInf)) Double.NaN else if (posInf) Double.POSITIVE_INFINITY else if (negInf) Double.NEGATIVE_INFINITY
            else if (count == 0) -0.0 else if (sum.signum() == 0) (if (allNegZero) -0.0 else 0.0) else sum.toDouble()
        }
        method(M, "hypot", 2) { _, a, _ -> var s = 0.0; var inf = false; var nan = false; for (v in a) { val d = JS.toNumber(v); if (d.isInfinite()) inf = true; if (d.isNaN()) nan = true; s += d * d }; if (inf) Double.POSITIVE_INFINITY else if (nan) Double.NaN else sqrt(s) }
        val rnd = java.util.Random()
        method(M, "random", 0) { _, _, _ -> rnd.nextDouble() }

        // ---- BigInt
        val B = ctor("BigInt", 1, bigintProto) { _, a, nt ->
            if (nt != null) throw typeError("BigInt is not a constructor")
            val p = JS.toPrimitive(a.arg(0), "number")
            when (p) {
                is Double -> { if (!p.isFinite() || p != floor(p)) throw rangeError("The number ${JSNumber.toString(p)} cannot be converted to a BigInt because it is not an integer"); BigDecimal(p).toBigInteger() }
                else -> toBigInt(r, p)
            }
        }
        fun big(t: Any?): BigInteger = t as? BigInteger ?: (t as? JSBoxed)?.value as? BigInteger ?: throw typeError("BigInt.prototype method requires that 'this' be a BigInt")
        method(bigintProto, "toString", 0) { t, a, _ -> val bv = big(t); val radix = if (a.arg(0) === Undefined) 10 else JS.toIntegerOrInfinity(a.arg(0)).toInt(); if (radix < 2 || radix > 36) throw rangeError("toString() radix argument must be between 2 and 36"); bv.toString(radix) }
        method(bigintProto, "valueOf", 0) { t, _, _ -> big(t) }
        method(bigintProto, "toLocaleString", 0) { t, _, _ -> java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(big(t)) }
        bigintProto.defineData(symToStringTag, "BigInt", PC)
        method(B, "asUintN", 2) { _, a, _ -> val bits = JS.toIndex(a.arg(0)).toInt(); val v = toBigInt(r, a.arg(1)); v.mod(BigInteger.ONE.shiftLeft(bits)) }
        method(B, "asIntN", 2) { _, a, _ -> val bits = JS.toIndex(a.arg(0)).toInt(); if (bits == 0) BigInteger.ZERO else { val v = toBigInt(r, a.arg(1)); val m = v.mod(BigInteger.ONE.shiftLeft(bits)); if (m >= BigInteger.ONE.shiftLeft(bits - 1)) m.subtract(BigInteger.ONE.shiftLeft(bits)) else m } }
    }

    fun toBigInt(r: Realm, v: Any?): BigInteger = when (val p = JS.toPrimitive(v, "number")) {
        is BigInteger -> p
        is Boolean -> if (p) BigInteger.ONE else BigInteger.ZERO
        is String -> JS.stringToBigInt(p) ?: throw r.syntaxError("Cannot convert $p to a BigInt")
        is Double -> throw r.typeError("Cannot convert ${JSNumber.toString(p)} to a BigInt")
        else -> throw r.typeError("Cannot convert ${JS.toStringSafe(p)} to a BigInt")
    }
}
