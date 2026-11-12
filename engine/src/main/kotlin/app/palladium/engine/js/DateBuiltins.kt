package app.palladium.engine.js

import java.time.Instant
import java.time.ZoneId
import kotlin.math.*

class JSDate(proto: JSObject?, var time: Double) : JSObject(proto) { override val className get() = "Date" }

object DateBuiltins {
    const val msPerDay = 86400000.0
    private val zone: ZoneId get() = ZoneId.systemDefault()

    fun day(t: Double) = floor(t / msPerDay)
    fun timeWithinDay(t: Double) = ((t % msPerDay) + msPerDay) % msPerDay
    fun daysInYear(y: Double) = if (y % 4 != 0.0) 365.0 else if (y % 100 != 0.0) 366.0 else if (y % 400 != 0.0) 365.0 else 366.0
    fun dayFromYear(y: Double) = 365 * (y - 1970) + floor((y - 1969) / 4) - floor((y - 1901) / 100) + floor((y - 1601) / 400)
    fun timeFromYear(y: Double) = msPerDay * dayFromYear(y)
    fun yearFromTime(t: Double): Double {
        var y = floor(t / (msPerDay * 365.2425)) + 1970
        while (timeFromYear(y) > t) y--
        while (timeFromYear(y + 1) <= t) y++
        return y
    }
    fun inLeap(t: Double) = daysInYear(yearFromTime(t)) == 366.0
    fun dayWithinYear(t: Double) = day(t) - dayFromYear(yearFromTime(t))
    private val cum = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334, 365)
    fun monthFromTime(t: Double): Double {
        val d = dayWithinYear(t); val leap = if (inLeap(t)) 1 else 0
        for (m in 0 until 12) { val end = cum[m + 1] + (if (m >= 1) leap else 0); if (d < end) return m.toDouble() }
        return 11.0
    }
    fun dateFromTime(t: Double): Double { val d = dayWithinYear(t); val m = monthFromTime(t).toInt(); val leap = if (inLeap(t) && m >= 2) 1 else 0; return d - cum[m] - leap + 1 }
    fun weekDay(t: Double) = ((day(t) + 4) % 7 + 7) % 7
    fun hourFromTime(t: Double) = floor(timeWithinDay(t) / 3600000.0)
    fun minFromTime(t: Double) = floor(timeWithinDay(t) / 60000.0) % 60
    fun secFromTime(t: Double) = floor(timeWithinDay(t) / 1000.0) % 60
    fun msFromTime(t: Double) = timeWithinDay(t) % 1000

    fun makeTime(h: Double, m: Double, s: Double, ms: Double): Double {
        if (!h.isFinite() || !m.isFinite() || !s.isFinite() || !ms.isFinite()) return Double.NaN
        return truncate(h) * 3600000.0 + truncate(m) * 60000.0 + truncate(s) * 1000.0 + truncate(ms)
    }
    fun makeDay(y: Double, m: Double, d: Double): Double {
        if (!y.isFinite() || !m.isFinite() || !d.isFinite()) return Double.NaN
        val ym = truncate(y) + floor(truncate(m) / 12); val mn = ((truncate(m) % 12) + 12) % 12
        if (abs(ym) > 400000) return Double.NaN
        val t = timeFromYear(ym) + (cum[mn.toInt()] + (if (mn >= 2 && daysInYear(ym) == 366.0) 1 else 0)) * msPerDay
        return day(t) + truncate(d) - 1
    }
    fun makeDate(day: Double, time: Double) = if (!day.isFinite() || !time.isFinite()) Double.NaN else day * msPerDay + time
    fun timeClip(t: Double) = if (!t.isFinite() || abs(t) > 8.64e15) Double.NaN else truncate(t) + 0.0

    fun offsetMs(utc: Double): Double = if (utc.isNaN()) 0.0 else zone.rules.getOffset(Instant.ofEpochMilli(utc.toLong().coerceIn(-8_640_000_000_000_000L, 8_640_000_000_000_000L))).totalSeconds * 1000.0
    fun localTime(t: Double) = t + offsetMs(t)
    fun utc(local: Double): Double { if (local.isNaN()) return local; val guess = local - offsetMs(local); return local - offsetMs(guess) }

    private val days = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val months = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private fun p2(v: Double) = v.toInt().toString().padStart(2, '0')
    private fun yearStr(y: Double) = if (y >= 0) y.toInt().toString().padStart(4, '0') else "-" + (-y).toInt().toString().padStart(6, '0')

    fun dateString(t: Double): String { val l = localTime(t); return "${days[weekDay(l).toInt()]} ${months[monthFromTime(l).toInt()]} ${p2(dateFromTime(l))} ${yearStr(yearFromTime(l))}" }
    fun timeString(t: Double): String {
        val l = localTime(t); val off = offsetMs(t) / 60000; val sign = if (off >= 0) "+" else "-"; val ao = abs(off)
        val tzName = zone.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.US).let { n -> java.util.TimeZone.getTimeZone(zone).getDisplayName(java.util.TimeZone.getTimeZone(zone).inDaylightTime(java.util.Date(t.toLong())), java.util.TimeZone.LONG, java.util.Locale.US) }
        return "${p2(hourFromTime(l))}:${p2(minFromTime(l))}:${p2(secFromTime(l))} GMT$sign${p2(floor(ao / 60))}${p2(ao % 60)} ($tzName)"
    }
    fun isoString(t: Double): String {
        val y = yearFromTime(t)
        val ys = if (y in 0.0..9999.0) y.toInt().toString().padStart(4, '0') else (if (y < 0) "-" else "+") + abs(y).toInt().toString().padStart(6, '0')
        return "$ys-${p2(monthFromTime(t) + 1)}-${p2(dateFromTime(t))}T${p2(hourFromTime(t))}:${p2(minFromTime(t))}:${p2(secFromTime(t))}.${msFromTime(t).toInt().toString().padStart(3, '0')}Z"
    }
    fun utcString(t: Double) = "${days[weekDay(t).toInt()]}, ${p2(dateFromTime(t))} ${months[monthFromTime(t).toInt()]} ${yearStr(yearFromTime(t))} ${p2(hourFromTime(t))}:${p2(minFromTime(t))}:${p2(secFromTime(t))} GMT"

    /** Date.parse: ISO format plus common RFC 2822 / toString variants. */
    fun parse(s0: String): Double {
        val s = s0.trim()
        val iso = ISO_DATE.find(s)
        if (iso != null) {
            val g = iso.groupValues
            if (g[1] == "-000000") return Double.NaN
            val y = g[1].toDouble(); val mo = if (g[2].isEmpty()) 0.0 else g[2].toDouble() - 1; val d = if (g[3].isEmpty()) 1.0 else g[3].toDouble()
            val h = if (g[4].isEmpty()) 0.0 else g[4].toDouble(); val mi = if (g[5].isEmpty()) 0.0 else g[5].toDouble(); val se = if (g[6].isEmpty()) 0.0 else g[6].toDouble()
            val ms = if (g[7].isEmpty()) 0.0 else (g[7] + "00").substring(0, 3).toDouble()
            if (mo > 11 || d > 31 || d < 1 || h > 24 || mi > 59 || se > 59 || (h == 24.0 && (mi > 0 || se > 0 || ms > 0))) return Double.NaN
            var t = makeDate(makeDay(y, mo, d), makeTime(h, mi, se, ms))
            val tz = g[8]
            t = when {
                tz.equals("Z", true) -> t
                tz.isNotEmpty() -> { val sign = if (tz[0] == '-') -1 else 1; val digits = tz.substring(1).replace(":", ""); t - sign * (digits.substring(0, 2).toInt() * 3600000.0 + digits.substring(2, 4).toInt() * 60000.0) }
                g[4].isEmpty() -> t   // date-only forms are UTC
                else -> utc(t)
            }
            return timeClip(t)
        }
        // RFC/legacy: e.g. "Tue, 07 Oct 2025 12:00:00 GMT", "October 7, 2025 10:00:00", "Tue Oct 07 2025 12:00:00 GMT+0200 (CEST)", "10/07/2025"
        val monthNames = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        val toks = s.replace(",", " ").replace(PAREN_NOTE, " ").split(WS_RUN).filter { it.isNotEmpty() }
        var y: Double? = null; var mo: Double? = null; var d: Double? = null; var h = 0.0; var mi = 0.0; var se = 0.0; var offset: Double? = null; var pm: Boolean? = null
        for (tk in toks) {
            val l = tk.lowercase()
            val mIdx = monthNames.indexOfFirst { l.startsWith(it) }
            when {
                mIdx >= 0 && l.length >= 3 && l.all { it.isLetter() } -> mo = mIdx.toDouble()
                l in listOf("am", "pm") -> pm = l == "pm"
                l.startsWith("gmt") || l.startsWith("utc") || l == "z" -> { val rest = l.substring(if (l == "z") 1 else 3); offset = if (rest.isEmpty()) 0.0 else tzOffset(rest) }
                l.matches(TZ_NUM) -> offset = tzOffset(l)
                l.contains(':') -> { val p = l.split(':'); h = p[0].toDoubleOrNull() ?: return Double.NaN; mi = p.getOrNull(1)?.toDoubleOrNull() ?: 0.0; se = p.getOrNull(2)?.toDoubleOrNull() ?: 0.0 }
                l.matches(MDY) -> { val p = l.split('/'); mo = p[0].toDouble() - 1; d = p[1].toDouble(); y = p[2].toDouble().let { if (it < 100) it + 1900 + (if (it < 50) 100 else 0) else it } }
                l.matches(YMD) -> { val p = l.split('/'); y = p[0].toDouble(); mo = p[1].toDouble() - 1; d = p[2].toDouble() }
                l.matches(DIGITS) -> { val n = l.toDouble(); if (d == null && n <= 31 && l.length <= 2) d = n else y = n }
                l in listOf("est" , "edt", "cst", "cdt", "mst", "mdt", "pst", "pdt") -> offset = mapOf("est" to -5.0, "edt" to -4.0, "cst" to -6.0, "cdt" to -5.0, "mst" to -7.0, "mdt" to -6.0, "pst" to -8.0, "pdt" to -7.0)[l]!! * 3600000
                l.all { it.isLetter() } -> {}
                else -> return Double.NaN
            }
        }
        if (y == null || mo == null) return Double.NaN
        if (pm == true && h < 12) h += 12; if (pm == false && h == 12.0) h = 0.0
        val t = makeDate(makeDay(y!!, mo!!, d ?: 1.0), makeTime(h, mi, se, 0.0))
        return timeClip(if (offset != null) t - offset!! else utc(t))
    }
    private fun tzOffset(s: String): Double { val sign = if (s.startsWith("-")) -1 else 1; val dg = s.trimStart('+', '-').replace(":", "").padEnd(4, '0'); return sign * (dg.substring(0, 2).toDouble() * 3600000 + dg.substring(2, 4).toDouble() * 60000) }

    fun install(r: Realm) = with(r) {
        val P = JSObject(objectProto)
        dateProto = P
        val D = ctor("Date", 7, P) { _, a, nt ->
            if (nt == null) return@ctor dateString(currentTimeMillis()) + " " + timeString(currentTimeMillis())
            val t: Double = when (a.size) {
                0 -> currentTimeMillis()
                1 -> {
                    val v = a[0]
                    if (v is JSDate) v.time else {
                        val p = JS.toPrimitive(v)
                        if (p is String) parse(p) else timeClip(JS.toNumber(p))
                    }
                }
                else -> {
                    val n = a.map { JS.toNumber(it) }
                    var y = n[0]; if (!y.isNaN()) { val yi = truncate(y); if (yi in 0.0..99.0) y = 1900 + yi }
                    timeClip(utc(makeDate(makeDay(y, n[1], n.getOrElse(2) { 1.0 }), makeTime(n.getOrElse(3) { 0.0 }, n.getOrElse(4) { 0.0 }, n.getOrElse(5) { 0.0 }, n.getOrElse(6) { 0.0 }))))
                }
            }
            JSDate(protoFromCtor(nt, P), t)
        }
        method(D, "now", 0) { _, _, _ -> currentTimeMillis() }
        method(D, "parse", 1) { _, a, _ -> parse(JS.toString(a.arg(0))) }
        method(D, "UTC", 7) { _, a, _ ->
            val n = a.map { JS.toNumber(it) }
            var y = n.getOrElse(0) { Double.NaN }; if (!y.isNaN()) { val yi = truncate(y); if (yi in 0.0..99.0) y = 1900 + yi }
            timeClip(makeDate(makeDay(y, n.getOrElse(1) { 0.0 }, n.getOrElse(2) { 1.0 }), makeTime(n.getOrElse(3) { 0.0 }, n.getOrElse(4) { 0.0 }, n.getOrElse(5) { 0.0 }, n.getOrElse(6) { 0.0 })))
        }
        fun dt(t: Any?): JSDate = t as? JSDate ?: throw typeError("this is not a Date object.")
        fun getter(name: String, local: Boolean, f: (Double) -> Double) = method(P, name, 0) { t, _, _ -> val tv = dt(t).time; if (tv.isNaN()) Double.NaN else f(if (local) localTime(tv) else tv) }
        for (local in listOf(true, false)) {
            val u = if (local) "" else "UTC"
            getter("get${u}FullYear", local, ::yearFromTime); getter("get${u}Month", local, ::monthFromTime); getter("get${u}Date", local, ::dateFromTime); getter("get${u}Day", local, ::weekDay)
            getter("get${u}Hours", local, ::hourFromTime); getter("get${u}Minutes", local, ::minFromTime); getter("get${u}Seconds", local, ::secFromTime); getter("get${u}Milliseconds", local, ::msFromTime)
        }
        getter("getYear", true) { yearFromTime(it) - 1900 }
        method(P, "getTime", 0) { t, _, _ -> dt(t).time }
        method(P, "valueOf", 0) { t, _, _ -> dt(t).time }
        method(P, "getTimezoneOffset", 0) { t, _, _ -> val tv = dt(t).time; if (tv.isNaN()) Double.NaN else -offsetMs(tv) / 60000 }
        method(P, "setTime", 1) { t, a, _ -> val d = dt(t); d.time = timeClip(JS.toNumber(a.arg(0))); d.time }
        fun setter(name: String, local: Boolean, len: Int, f: (Double, List<Double>) -> Double) = method(P, name, len) { t, a, _ ->
            val d = dt(t)
            val args = a.map { JS.toNumber(it) }
            var tv = d.time
            if (tv.isNaN() && !name.contains("FullYear")) { return@method Double.NaN }
            if (tv.isNaN()) tv = 0.0
            val base = if (local) localTime(tv) else tv
            val nt = f(base, args)
            d.time = timeClip(if (local) utc(nt) else nt)
            d.time
        }
        for (local in listOf(true, false)) {
            val u = if (local) "" else "UTC"
            setter("set${u}Milliseconds", local, 1) { t, a -> makeDate(day(t), makeTime(hourFromTime(t), minFromTime(t), secFromTime(t), a.getOrElse(0) { Double.NaN })) }
            setter("set${u}Seconds", local, 2) { t, a -> makeDate(day(t), makeTime(hourFromTime(t), minFromTime(t), a.getOrElse(0) { Double.NaN }, a.getOrElse(1) { msFromTime(t) })) }
            setter("set${u}Minutes", local, 3) { t, a -> makeDate(day(t), makeTime(hourFromTime(t), a.getOrElse(0) { Double.NaN }, a.getOrElse(1) { secFromTime(t) }, a.getOrElse(2) { msFromTime(t) })) }
            setter("set${u}Hours", local, 4) { t, a -> makeDate(day(t), makeTime(a.getOrElse(0) { Double.NaN }, a.getOrElse(1) { minFromTime(t) }, a.getOrElse(2) { secFromTime(t) }, a.getOrElse(3) { msFromTime(t) })) }
            setter("set${u}Date", local, 1) { t, a -> makeDate(makeDay(yearFromTime(t), monthFromTime(t), a.getOrElse(0) { Double.NaN }), timeWithinDay(t)) }
            setter("set${u}Month", local, 2) { t, a -> makeDate(makeDay(yearFromTime(t), a.getOrElse(0) { Double.NaN }, a.getOrElse(1) { dateFromTime(t) }), timeWithinDay(t)) }
            setter("set${u}FullYear", local, 3) { t, a -> makeDate(makeDay(a.getOrElse(0) { Double.NaN }, a.getOrElse(1) { monthFromTime(t) }, a.getOrElse(2) { dateFromTime(t) }), timeWithinDay(t)) }
        }
        setter("setYear", true, 1) { t, a -> val y = a.getOrElse(0) { Double.NaN }; val yy = if (truncate(y) in 0.0..99.0) 1900 + truncate(y) else y; makeDate(makeDay(yy, monthFromTime(t), dateFromTime(t)), timeWithinDay(t)) }
        fun fmt(t: Any?, f: (Double) -> String): String { val tv = dt(t).time; return if (tv.isNaN()) "Invalid Date" else f(tv) }
        method(P, "toString", 0) { t, _, _ -> fmt(t) { dateString(it) + " " + timeString(it) } }
        method(P, "toDateString", 0) { t, _, _ -> fmt(t) { dateString(it) } }
        method(P, "toTimeString", 0) { t, _, _ -> fmt(t) { timeString(it) } }
        method(P, "toUTCString", 0) { t, _, _ -> fmt(t) { utcString(it) } }
        P.defineData("toGMTString", P.getOwnData("toUTCString"), PWC)
        method(P, "toISOString", 0) { t, _, _ -> val tv = dt(t).time; if (tv.isNaN()) throw rangeError("Invalid time value"); isoString(tv) }
        method(P, "toJSON", 1) { t, _, _ -> val o = JS.toObject(t); val tv = JS.toPrimitive(o, "number"); if (tv is Double && !tv.isFinite()) JSNull else call(o.get("toISOString", o), o, emptyArray()) }
        method(P, "toLocaleString", 0) { t, a, _ -> fmt(t) { IntlBuiltins.formatDate(it, a.arg(0), a.arg(1), "datetime") } }
        method(P, "toLocaleDateString", 0) { t, a, _ -> fmt(t) { IntlBuiltins.formatDate(it, a.arg(0), a.arg(1), "date") } }
        method(P, "toLocaleTimeString", 0) { t, a, _ -> fmt(t) { IntlBuiltins.formatDate(it, a.arg(0), a.arg(1), "time") } }
        method(P, symToPrimitive, "[Symbol.toPrimitive]", 1) { t, a, _ ->
            if (t !is JSObject) throw typeError("Date.prototype[Symbol.toPrimitive] called on non-object")
            val hint = a.arg(0)
            val order = when (hint) { "string", "default" -> listOf("toString", "valueOf"); "number" -> listOf("valueOf", "toString"); else -> throw typeError("Invalid hint: ${JS.toStringSafe(hint)}") }
            var res: Any? = null
            for (m in order) { val f = t.get(m, t); if (JS.isCallable(f)) { val v = call(f, t, emptyArray()); if (v !is JSObject) { res = v; break } } }
            res ?: throw typeError("Cannot convert object to primitive value")
        }
        P.props[symToPrimitive]!!.flags = PC
    }
    lateinit var dateProto: JSObject
}

private val PAREN_NOTE = Regex("\\(.*?\\)")
private val WS_RUN = Regex("\\s+")
private val TZ_NUM = Regex("[+-]\\d{4}")
private val MDY = Regex("\\d{1,2}/\\d{1,2}/\\d{2,4}")
private val YMD = Regex("\\d{4}/\\d{1,2}/\\d{1,2}")
private val DIGITS = Regex("\\d+")

private val ISO_DATE = Regex("^([+-]\\d{6}|\\d{4})(?:-(\\d{2})(?:-(\\d{2}))?)?(?:[T ](\\d{2}):(\\d{2})(?::(\\d{2})(?:[.,](\\d{1,9}))?)?)?\\s*(Z|[+-]\\d{2}:?\\d{2})?$", RegexOption.IGNORE_CASE)
