package app.palladium.engine.js

import java.math.BigInteger
import kotlin.math.*

object Undefined { override fun toString() = "undefined" }
object JSNull { override fun toString() = "null" }
/** Marker for array holes and uninitialized (TDZ) bindings. */
object Hole { override fun toString() = "<hole>" }
object TDZ { override fun toString() = "<tdz>" }

class JSSymbol(val description: String?, val registryKey: String? = null) {
    override fun toString() = "Symbol(${description ?: ""})"
}

/** Private class element key (#name); identity-based. */
class PrivateKey(val name: String) { override fun toString() = "#$name" }

/** Thrown by the VM to abort a runaway or cancelled script. Not an Exception, so neither JS nor Kotlin handlers catch it. */
class ScriptTerminated(msg: String) : Error(msg, null, false, false)

class JSException(val value: Any?) : RuntimeException(null, null, false, false) {
    override val message: String get() = try { describe(value) } catch (e: Throwable) { "JS exception" }
    companion object {
        fun describe(v: Any?): String {
            if (v is JSObject) {
                val name = v.getOwnData("name") ?: v.proto?.let { p -> JS.getSimple(p, "name") }
                val msg = JS.getSimple(v, "message")
                if (msg != null && msg != Undefined) return "${if (name is String) name else "Error"}: ${JS.toStringSafe(msg)}"
            }
            return JS.toStringSafe(v)
        }
    }
}

object JSNumber {
    /** Number::toString(10) per ECMA-262. */
    fun toString(d: Double): String {
        if (d.isNaN()) return "NaN"
        if (d == 0.0) return "0"
        if (d.isInfinite()) return if (d > 0) "Infinity" else "-Infinity"
        if (d < 0) return "-" + toString(-d)
        if (d == floor(d) && d < 1e21) {
            if (d < 9.007199254740992E15) return d.toLong().toString()
        }
        // shortest round-trip digits from Java's algorithm, then reformat per spec
        val js = java.lang.Double.toString(d)
        val ePos = js.indexOf('E')
        val mant = if (ePos >= 0) js.substring(0, ePos) else js
        var exp10 = if (ePos >= 0) js.substring(ePos + 1).toInt() else 0
        val dot = mant.indexOf('.')
        val intPart = if (dot >= 0) mant.substring(0, dot) else mant
        val fracPart = if (dot >= 0) mant.substring(dot + 1) else ""
        var digits = intPart + fracPart
        var e = intPart.length + exp10      // value = 0.digits * 10^e
        val lead = digits.indexOfFirst { it != '0' }
        digits = digits.substring(lead); e -= lead
        digits = digits.trimEnd('0').ifEmpty { "0" }
        // Java prints 4.9E-324 for the smallest denormal where the shortest digits that round-trip are "5": try one digit fewer
        if (d < java.lang.Double.MIN_NORMAL && digits.length > 1) for (cand in digits.substring(0, digits.length - 1).let { lo -> (lo.toLong() + 1).toString().let { hi -> if (digits.last() >= '5') listOf(hi, lo) else listOf(lo, hi) } })
            if (cand.length == digits.length - 1 && "0.${cand}E$e".toDouble() == d) { digits = cand; break }
        val k = digits.length
        return when {
            k <= e && e <= 21 -> digits + "0".repeat(e - k)
            0 < e && e <= 21 -> digits.substring(0, e) + "." + digits.substring(e)
            -6 < e && e <= 0 -> "0." + "0".repeat(-e) + digits
            else -> {
                val x = e - 1
                val sign = if (x >= 0) "+" else "-"
                if (k == 1) "${digits}e$sign${abs(x)}" else "${digits[0]}.${digits.substring(1)}e$sign${abs(x)}"
            }
        }
    }

    fun toRadix(d0: Double, radix: Int): String {
        if (radix == 10) return toString(d0)
        if (d0.isNaN()) return "NaN"
        if (d0.isInfinite()) return if (d0 > 0) "Infinity" else "-Infinity"
        val neg = d0 < 0; val d = abs(d0)
        var ip = floor(d); var fp = d - ip
        val sb = StringBuilder()
        if (ip == 0.0) sb.append('0')
        else if (ip < 9.007199254740992E15) sb.append(ip.toLong().toString(radix))
        else sb.append(java.math.BigDecimal(ip).toBigInteger().toString(radix))
        if (fp > 0) {
            sb.append('.')
            var n = 0
            // precision of a double in this radix
            val maxDigits = (52 / (ln(radix.toDouble()) / ln(2.0))).toInt() + 1
            while (fp > 0 && n < maxDigits) { fp *= radix; val dgt = floor(fp).toInt(); sb.append(Character.forDigit(dgt, radix)); fp -= dgt; n++ }
        }
        return (if (neg) "-" else "") + sb.toString()
    }

    fun parse(s0: String): Double {
        val s = s0.trim { it.isWhitespace() || it == ' ' || it == '﻿' || it == ' ' || it == ' ' || Character.isSpaceChar(it) }
        if (s.isEmpty()) return 0.0
        if (s.length > 2 && s[0] == '0') {
            when (s[1]) {
                'x', 'X' -> return parseRadixStrict(s.substring(2), 16)
                'o', 'O' -> return parseRadixStrict(s.substring(2), 8)
                'b', 'B' -> return parseRadixStrict(s.substring(2), 2)
            }
        }
        when (s) { "Infinity", "+Infinity" -> return Double.POSITIVE_INFINITY; "-Infinity" -> return Double.NEGATIVE_INFINITY }
        // validate StrDecimalLiteral
        var i = 0
        if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
        val ds = i
        while (i < s.length && s[i].isDigit()) i++
        var digits = i - ds
        if (i < s.length && s[i] == '.') { i++; val fs = i; while (i < s.length && s[i].isDigit()) i++; digits += i - fs }
        if (digits == 0) return Double.NaN
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) { i++; if (i < s.length && (s[i] == '+' || s[i] == '-')) i++; val es = i; while (i < s.length && s[i].isDigit()) i++; if (i == es) return Double.NaN }
        if (i != s.length) return Double.NaN
        return try { s.toDouble() } catch (e: NumberFormatException) { Double.NaN }
    }
    private fun parseRadixStrict(s: String, radix: Int): Double {
        if (s.isEmpty() || s.any { Character.digit(it, radix) < 0 }) return Double.NaN
        return BigInteger(s, radix).toDouble()
    }
}

/** Core abstract operations. */
object JS {
    /** Longest string a script can build; beyond it a RangeError, so `s += s` can't exhaust the app's memory. */
    const val MAX_STRING = 1 shl 26
    fun typeOf(v: Any?): String = when (v) {
        Undefined, null -> "undefined"
        JSNull -> "object"
        is Boolean -> "boolean"
        is Double, is Int -> "number"
        is String -> "string"
        is JSSymbol -> "symbol"
        is BigInteger -> "bigint"
        is JSFunctionBase -> "function"
        is JSObject -> if (v.isCallable) "function" else "object"
        else -> "object"
    }

    fun isNullish(v: Any?) = v === Undefined || v === JSNull || v == null

    fun toBoolean(v: Any?): Boolean = when (v) {
        is Boolean -> v
        Undefined, JSNull, null -> false
        is Double -> !(v == 0.0 || v.isNaN())
        is Int -> v != 0
        is String -> v.isNotEmpty()
        is BigInteger -> v.signum() != 0
        else -> true
    }

    fun toNumber(v: Any?): Double = when (v) {
        is Double -> v
        is Int -> v.toDouble()
        Undefined, null -> Double.NaN
        JSNull -> 0.0
        is Boolean -> if (v) 1.0 else 0.0
        is String -> JSNumber.parse(v)
        is JSSymbol -> throw Realm.current().typeError("Cannot convert a Symbol value to a number")
        is BigInteger -> throw Realm.current().typeError("Cannot convert a BigInt value to a number")
        is JSObject -> toNumber(toPrimitive(v, "number"))
        else -> Double.NaN
    }

    /** ToNumeric: returns Double or BigInteger. */
    fun toNumeric(v: Any?): Any {
        if (v is Double) return v
        val p = if (v is JSObject) toPrimitive(v, "number") else v
        if (p is BigInteger) return p
        return toNumber(p)
    }

    fun toString(v: Any?): String = when (v) {
        is String -> v
        is Double -> JSNumber.toString(v)
        is Int -> v.toString()
        Undefined, null -> "undefined"
        JSNull -> "null"
        is Boolean -> if (v) "true" else "false"
        is BigInteger -> v.toString()
        is JSSymbol -> throw Realm.current().typeError("Cannot convert a Symbol value to a string")
        is JSObject -> toString(toPrimitive(v, "string"))
        else -> v.toString()
    }

    fun toStringSafe(v: Any?): String = try {
        when (v) { is JSSymbol -> v.toString(); is JSObject -> if (v is JSFunctionBase) "function ${v.debugName()}" else toString(v); else -> toString(v) }
    } catch (e: Throwable) { "[object]" }

    fun toPropertyKey(v: Any?): Any = when (v) {
        is String -> v
        is JSSymbol -> v
        is Double -> JSNumber.toString(v)
        is Int -> v.toString()
        is PrivateKey -> v
        is JSObject -> toPropertyKey(toPrimitive(v, "string"))
        else -> toString(v)
    }

    fun toPrimitive(v: Any?, hint: String = "default"): Any? {
        if (v !is JSObject) return v
        val realm = Realm.current()
        val ex = v.get(realm.symToPrimitive, v)
        if (!isNullish(ex)) {
            if (!isCallable(ex)) throw realm.typeError("Symbol.toPrimitive is not a function")
            val r = realm.call(ex, v, arrayOf(hint))
            if (r is JSObject) throw realm.typeError("Cannot convert object to primitive value")
            return r
        }
        val order = if (hint == "string") listOf("toString", "valueOf") else listOf("valueOf", "toString")
        for (m in order) {
            val f = v.get(m, v)
            if (isCallable(f)) { val r = realm.call(f, v, emptyArray()); if (r !is JSObject) return r }
        }
        throw realm.typeError("Cannot convert object to primitive value")
    }

    fun toObject(v: Any?): JSObject {
        val realm = Realm.current()
        return when (v) {
            is JSObject -> v
            Undefined, JSNull, null -> throw realm.typeError("Cannot convert undefined or null to object")
            else -> realm.wrapPrimitive(v)
        }
    }

    fun isCallable(v: Any?) = v is JSObject && v.isCallable
    fun isConstructor(v: Any?) = v is JSObject && v.isConstructor

    fun toIntegerOrInfinity(v: Any?): Double {
        val d = toNumber(v)
        if (d.isNaN() || d == 0.0) return 0.0
        if (d.isInfinite()) return d
        return if (d < 0) ceil(d) else floor(d)
    }
    fun toInt32(v: Any?): Int { val d = if (v is Double) v else toNumber(v); return toInt32(d) }
    fun toInt32(d: Double): Int {
        if (d.isNaN() || d.isInfinite()) return 0
        if (d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) return d.toInt()
        val m = (if (d < 0) ceil(d) else floor(d)).rem(4294967296.0)
        return m.toLong().toInt()
    }
    fun toUint32(v: Any?): Long = toInt32(v).toLong() and 0xFFFFFFFFL
    fun toUint16(v: Any?): Int = toInt32(v) and 0xFFFF
    fun toLength(v: Any?): Long { val d = toIntegerOrInfinity(v); if (d <= 0) return 0; return min(d, 9007199254740991.0).toLong() }
    fun toIndex(v: Any?): Long { if (v === Undefined) return 0; val d = toIntegerOrInfinity(v); if (d < 0 || d > 9007199254740991.0) throw Realm.current().rangeError("Invalid index"); return d.toLong() }

    fun num(d: Double): Any = d

    // ---------------------------------------------------------------- equality
    fun strictEquals(a: Any?, b: Any?): Boolean {
        if (a is Double && b is Double) return a == b   // NaN != NaN, 0.0 == -0.0 via primitive compare
        if (a is String && b is String) return a == b
        if (a is Boolean && b is Boolean) return a == b
        if (a is BigInteger && b is BigInteger) return a == b
        if (a is Double && b is Int) return a == b.toDouble()
        if (a is Int && b is Double) return a.toDouble() == b
        return a === b || (a === Undefined && b == null) || (a == null && b === Undefined)
    }

    fun sameValueZero(a: Any?, b: Any?): Boolean {
        if (a is Double && b is Double) return (a.isNaN() && b.isNaN()) || a == b
        return strictEquals(a, b)
    }
    fun sameValue(a: Any?, b: Any?): Boolean {
        if (a is Double && b is Double) { if (a.isNaN() && b.isNaN()) return true; if (a == 0.0 && b == 0.0) return (1 / a) == (1 / b); return a == b }
        return strictEquals(a, b)
    }

    fun looseEquals(a: Any?, b: Any?): Boolean {
        if (typeOfType(a) == typeOfType(b)) return strictEquals(a, b)
        if (isNullish(a) && isNullish(b)) return true
        if (isNullish(a) || isNullish(b)) {
            // document.all quirk not supported
            return false
        }
        if ((a is Double || a is Int) && b is String) return toNumber(a) == JSNumber.parse(b)
        if (a is String && (b is Double || b is Int)) return JSNumber.parse(a) == toNumber(b)
        if (a is BigInteger && b is String) { val n = stringToBigInt(b) ?: return false; return a == n }
        if (a is String && b is BigInteger) return looseEquals(b, a)
        if (a is Boolean) return looseEquals(if (a) 1.0 else 0.0, b)
        if (b is Boolean) return looseEquals(a, if (b) 1.0 else 0.0)
        if ((a is Double || a is String || a is BigInteger || a is JSSymbol || a is Int) && b is JSObject) return looseEquals(a, toPrimitive(b))
        if (a is JSObject && (b is Double || b is String || b is BigInteger || b is JSSymbol || b is Int)) return looseEquals(toPrimitive(a), b)
        if (a is BigInteger && (b is Double || b is Int)) { val d = toNumber(b); return !d.isNaN() && !d.isInfinite() && d == floor(d) && java.math.BigDecimal(d).toBigInteger() == a }
        if ((a is Double || a is Int) && b is BigInteger) return looseEquals(b, a)
        return false
    }
    private fun typeOfType(v: Any?): Int = when (v) { Undefined, null -> 0; JSNull -> 1; is Boolean -> 2; is Double, is Int -> 3; is String -> 4; is JSSymbol -> 5; is BigInteger -> 6; else -> 7 }

    fun stringToBigInt(s0: String): BigInteger? {
        val s = s0.trim()
        if (s.isEmpty()) return BigInteger.ZERO
        return try {
            when {
                s.startsWith("0x") || s.startsWith("0X") -> BigInteger(s.substring(2), 16)
                s.startsWith("0o") || s.startsWith("0O") -> BigInteger(s.substring(2), 8)
                s.startsWith("0b") || s.startsWith("0B") -> BigInteger(s.substring(2), 2)
                else -> if (s.all { it.isDigit() || it == '-' || it == '+' }) BigInteger(s) else null
            }
        } catch (e: Exception) { null }
    }

    /** Fast property read without invoking getters (diagnostics). */
    fun getSimple(o: JSObject, key: String): Any? { var x: JSObject? = o; while (x != null) { val p = x.props[key]; if (p != null) return if (p.isAccessor) null else p.value; x = x.proto }; return null }

    /** Array index from a property key string, or -1. */
    fun arrayIndex(key: Any?): Int {
        if (key !is String) return -1
        val n = key.length
        if (n == 0 || n > 10) return -1
        val c0 = key[0]
        if (c0 < '0' || c0 > '9' || (c0 == '0' && n > 1)) return -1
        var v = 0L
        for (c in key) { if (c < '0' || c > '9') return -1; v = v * 10 + (c - '0') }
        return if (v < Int.MAX_VALUE) v.toInt() else -1
    }
}
