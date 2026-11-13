package app.palladium.engine.js

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.DayOfWeek
import java.time.Instant
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

class JSIntlObj(proto: JSObject?, val kind: String, val state: Any) : JSObject(proto) {
    var bound: JSObject? = null
    override val className get() = "Intl.$kind"
}

typealias Parts = List<Pair<String, String>>

object IntlBuiltins {
    private val DEFAULT_TAG = "en-US"

    // ------------------------------------------------------------------ option helpers
    private fun optsObj(r: Realm, v: Any?): JSObject? = when (v) { Undefined -> null; JSNull -> throw r.typeError("Cannot convert undefined or null to object"); else -> JS.toObject(v) }
    private fun optStr(r: Realm, o: JSObject?, name: String, allowed: List<String>? = null, def: String? = null): String? {
        if (o == null) return def
        val v = o.get(name, o); if (v === Undefined) return def
        val s = JS.toString(v)
        if (allowed != null && s !in allowed) throw r.rangeError("Value $s out of range for Intl options property $name")
        return s
    }
    private fun optInt(r: Realm, o: JSObject?, name: String, min: Int, max: Int, def: Int?): Int? {
        if (o == null) return def
        val v = o.get(name, o); if (v === Undefined) return def
        val d = JS.toNumber(v)
        if (d.isNaN() || d < min || d > max) throw r.rangeError("$name value is out of range.")
        return Math.floor(d).toInt()
    }
    private fun optBool(o: JSObject?, name: String): Boolean? { if (o == null) return null; val v = o.get(name, o); return if (v === Undefined) null else JS.toBoolean(v) }

    private val tagRe = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$")
    fun localeList(r: Realm, locales: Any?): List<String> {
        val raw = ArrayList<String>()
        when {
            locales === Undefined -> {}
            locales is String -> raw.add(locales)
            locales is JSObject && locales !is JSIntlObj -> { val n = r.lengthOf(locales).toInt(); for (i in 0 until n) { val v = locales.get(i.toString(), locales); if (v !is String && v !is JSObject) throw r.typeError("Language ID should be string or object."); raw.add(JS.toString(v)) } }
            locales === JSNull -> throw r.typeError("Incorrect locale information provided")
            else -> throw r.typeError("Incorrect locale information provided")
        }
        val out = ArrayList<String>()
        for (t in raw) {
            if (!tagRe.matches(t)) throw r.rangeError("Incorrect locale information provided")
            val tag = Locale.forLanguageTag(t).toLanguageTag()
            if (tag == "und") throw r.rangeError("Incorrect locale information provided")
            if (tag !in out) out.add(tag)
        }
        return out
    }
    fun resolveLocale(r: Realm, locales: Any?): Pair<Locale, String> {
        val l = localeList(r, locales)
        val tag = (l.firstOrNull() ?: DEFAULT_TAG).replace(UNICODE_EXT, "")
        return Locale.forLanguageTag(tag) to tag
    }

    // ------------------------------------------------------------------ numbers
    class NumFmt(
        val locale: Locale, val tag: String, val style: String, val currency: String?, val currencyDisplay: String, val currencySign: String,
        val unit: String?, val unitDisplay: String, val minInt: Int, val minFrac: Int, val maxFrac: Int, val minSig: Int, val maxSig: Int, val useSig: Boolean,
        val grouping: String, val notation: String, val compactDisplay: String, val signDisplay: String
    )

    private val unitShort = mapOf("kilometer" to "km", "meter" to "m", "centimeter" to "cm", "millimeter" to "mm", "mile" to "mi", "foot" to "ft", "inch" to "in", "yard" to "yd",
        "kilogram" to "kg", "gram" to "g", "pound" to "lb", "ounce" to "oz", "liter" to "L", "milliliter" to "mL", "celsius" to "°C", "fahrenheit" to "°F", "percent" to "%",
        "second" to "sec", "minute" to "min", "hour" to "hr", "day" to "day", "week" to "wk", "month" to "mth", "year" to "yr", "millisecond" to "ms",
        "byte" to "byte", "kilobyte" to "kB", "megabyte" to "MB", "gigabyte" to "GB", "terabyte" to "TB", "bit" to "bit", "degree" to "deg", "acre" to "ac", "hectare" to "ha")

    fun makeNumFmt(r: Realm, locales: Any?, options: Any?): NumFmt {
        val (loc, tag) = resolveLocale(r, locales); val o = optsObj(r, options)
        val style = optStr(r, o, "style", listOf("decimal", "percent", "currency", "unit"), "decimal")!!
        var currency = optStr(r, o, "currency")
        if (currency != null && !CURRENCY_CODE.matches(currency)) throw r.rangeError("Invalid currency code : $currency")
        if (style == "currency" && currency == null) throw r.typeError("Currency code is required with currency style.")
        currency = currency?.uppercase()
        val currencyDisplay = optStr(r, o, "currencyDisplay", listOf("code", "symbol", "narrowSymbol", "name"), "symbol")!!
        val currencySign = optStr(r, o, "currencySign", listOf("standard", "accounting"), "standard")!!
        val unit = optStr(r, o, "unit")
        if (style == "unit" && unit == null) throw r.typeError("Unit is required with unit style.")
        val unitDisplay = optStr(r, o, "unitDisplay", listOf("short", "narrow", "long"), "short")!!
        val notation = optStr(r, o, "notation", listOf("standard", "scientific", "engineering", "compact"), "standard")!!
        val compactDisplay = optStr(r, o, "compactDisplay", listOf("short", "long"), "short")!!
        val minInt = optInt(r, o, "minimumIntegerDigits", 1, 21, 1)!!
        val curDigits = if (style == "currency") try { java.util.Currency.getInstance(currency).defaultFractionDigits.coerceAtLeast(0) } catch (e: Exception) { 2 } else 0
        val defMin = if (style == "currency") curDigits else 0
        val defMax = when (style) { "currency" -> curDigits; "percent" -> 0; else -> 3 }
        val mnfd = optInt(r, o, "minimumFractionDigits", 0, 100, null); val mxfd = optInt(r, o, "maximumFractionDigits", 0, 100, null)
        val mnsd = optInt(r, o, "minimumSignificantDigits", 1, 21, null); val mxsd = optInt(r, o, "maximumSignificantDigits", 1, 21, null)
        val useSig = mnsd != null || mxsd != null
        var minFrac = mnfd ?: defMin; var maxFrac = mxfd ?: maxOf(defMax, minFrac)
        if (mnfd != null && mxfd == null) maxFrac = maxOf(defMax, mnfd)
        if (mnfd == null && mxfd != null) minFrac = minOf(defMin, mxfd)
        if (minFrac > maxFrac) throw r.rangeError("maximumFractionDigits value is out of range.")
        val minSig = mnsd ?: 1; val maxSig = mxsd ?: 21
        if (minSig > maxSig) throw r.rangeError("maximumSignificantDigits value is out of range.")
        val ug = o?.get("useGrouping", o)
        val grouping = when {
            o == null || ug === Undefined -> if (notation == "compact") "min2" else "auto"
            ug is String -> if (ug in listOf("min2", "auto", "always")) ug else if (ug == "true" || ug == "false") "auto" else "auto"
            JS.toBoolean(ug) -> "auto"
            else -> "false"
        }
        val signDisplay = optStr(r, o, "signDisplay", listOf("auto", "never", "always", "exceptZero", "negative"), "auto")!!
        val compactDefaults = notation == "compact" && mnfd == null && mxfd == null && !useSig
        return NumFmt(loc, tag, style, currency, currencyDisplay, currencySign, unit, unitDisplay, minInt, if (compactDefaults) 0 else minFrac, if (compactDefaults) -1 else maxFrac, minSig, maxSig, useSig, grouping, notation, compactDisplay, signDisplay)
    }

    private fun bd(d: Double): BigDecimal = BigDecimal(JSNumber.toString(d))

    private fun roundDigits(f: NumFmt, v: BigDecimal, compactAuto: Boolean = false): BigDecimal {
        var x = v
        if (f.useSig) {
            x = if (x.signum() == 0) x else x.round(MathContext(f.maxSig, RoundingMode.HALF_UP))
            val digits = if (x.signum() == 0) 1 else x.precision() - (if (x.scale() < 0) x.scale() else 0)
            val need = f.minSig - maxOf(x.precision(), 1)
            if (need > 0 && x.scale() >= 0) x = x.setScale(x.scale() + need)
            return x
        }
        if (compactAuto) {
            x = if (x.compareTo(BigDecimal(100)) >= 0) x.setScale(0, RoundingMode.HALF_UP) else x.round(MathContext(2, RoundingMode.HALF_UP))
            return x.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
        }
        x = x.setScale(f.maxFrac, RoundingMode.HALF_UP)
        if (x.scale() > f.minFrac) { x = x.stripTrailingZeros(); if (x.scale() < f.minFrac) x = x.setScale(f.minFrac) }
        return x
    }

    private fun groupInt(f: NumFmt, digits: String, sep: Char): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val doGroup = when (f.grouping) { "false" -> false; "min2" -> digits.length >= 5; else -> digits.length >= 4 }
        if (!doGroup) { out.add("integer" to digits); return out }
        val first = digits.length % 3
        var i = 0
        if (first > 0) { out.add("integer" to digits.substring(0, first)); i = first }
        while (i < digits.length) { if (out.isNotEmpty()) out.add("group" to sep.toString()); out.add("integer" to digits.substring(i, i + 3)); i += 3 }
        return out
    }

    fun numberParts(f: NumFmt, x: Double): Parts {
        val sym = DecimalFormatSymbols.getInstance(f.locale)
        val neg = x < 0 || (x == 0.0 && 1.0 / x < 0)
        val abs = Math.abs(x)
        val num = ArrayList<Pair<String, String>>()
        var isZero = false
        var suffixExp: Parts = emptyList()
        if (x.isNaN()) num.add("nan" to "NaN")
        else if (abs.isInfinite()) num.add("infinity" to "∞")
        else {
            var v = bd(abs)
            if (f.style == "percent") v = v.movePointRight(2)
            var compactSuffix = ""
            when (f.notation) {
                "compact" -> {
                    val suffixes = if (f.compactDisplay == "long") listOf("", " thousand", " million", " billion", " trillion") else listOf("", "K", "M", "B", "T")
                    var idx = if (v.signum() == 0) 0 else minOf(4, maxOf(0, (v.precision() - v.scale() - 1) / 3))
                    var scaled = v.movePointLeft(3 * idx)
                    var rounded = roundDigits(f, scaled, f.maxFrac < 0)
                    if (rounded.compareTo(BigDecimal(1000)) >= 0 && idx < 4) { idx++; scaled = v.movePointLeft(3 * idx); rounded = roundDigits(f, scaled, f.maxFrac < 0) }
                    v = rounded; compactSuffix = suffixes[idx]
                }
                "scientific", "engineering" -> {
                    var e = if (v.signum() == 0) 0 else v.precision() - v.scale() - 1
                    if (f.notation == "engineering") e = Math.floorDiv(e, 3) * 3
                    var m = roundDigits(NumFmt(f.locale, f.tag, f.style, f.currency, f.currencyDisplay, f.currencySign, f.unit, f.unitDisplay, f.minInt, f.minFrac, if (f.maxFrac < 0) 3 else f.maxFrac, f.minSig, f.maxSig, f.useSig, f.grouping, f.notation, f.compactDisplay, f.signDisplay), v.movePointLeft(e))
                    v = m
                    suffixExp = listOf("exponentSeparator" to "E", *(if (e < 0) listOf("exponentMinusSign" to "-") else emptyList()).toTypedArray(), "exponentInteger" to Math.abs(e).toString())
                }
                else -> v = roundDigits(f, v)
            }
            isZero = v.signum() == 0
            val plain = v.abs().toPlainString()
            val dot = plain.indexOf('.')
            var ip = if (dot < 0) plain else plain.substring(0, dot)
            val fp = if (dot < 0) "" else plain.substring(dot + 1)
            while (ip.length < f.minInt) ip = "0$ip"
            num.addAll(groupInt(f, ip, sym.groupingSeparator))
            if (fp.isNotEmpty()) { num.add("decimal" to sym.decimalSeparator.toString()); num.add("fraction" to fp) }
            num.addAll(suffixExp)
            if (compactSuffix.isNotEmpty()) { if (compactSuffix.startsWith(" ")) num.add("literal" to " "); num.add("compact" to compactSuffix.trim()) }
        }
        val signStr: String? = when (f.signDisplay) {
            "never" -> null
            "always" -> if (neg) "-" else "+"
            "exceptZero" -> if (isZero || x.isNaN()) null else if (neg) "-" else "+"
            "negative" -> if (neg && !isZero) "-" else null
            else -> if (neg && !x.isNaN()) "-" else null
        }
        val sign: Parts = when (signStr) { "-" -> listOf("minusSign" to "-"); "+" -> listOf("plusSign" to "+"); else -> emptyList() }
        val out = ArrayList<Pair<String, String>>()
        when (f.style) {
            "currency" -> {
                val cur = try { java.util.Currency.getInstance(f.currency) } catch (e: Exception) { null }
                val sy = when (f.currencyDisplay) {
                    "code" -> f.currency!!
                    "name" -> null
                    "narrowSymbol" -> cur?.getSymbol(Locale.US)?.let { s -> if (s.length > 1 && s.endsWith("$")) "$" else s } ?: f.currency!!
                    else -> cur?.getSymbol(f.locale) ?: f.currency!!
                }
                if (sy == null) {
                    out.addAll(sign); out.addAll(num); out.add("literal" to " "); out.add("currency" to (cur?.getDisplayName(f.locale)?.let { n -> if (isOne(abs)) n else if (n.endsWith("s")) n else n.replace("dollar", "dollars").replace("euro", "euros") } ?: f.currency!!))
                } else {
                    val prefix = try { (java.text.NumberFormat.getCurrencyInstance(f.locale) as DecimalFormat).toPattern().trimStart().startsWith("¤") } catch (e: Exception) { true }
                    val accounting = f.currencySign == "accounting" && signStr == "-"
                    if (accounting) out.add("literal" to "(") else out.addAll(sign)
                    if (prefix) { out.add("currency" to sy); if (f.currencyDisplay == "code" || sy.length > 1 && sy.last().isLetter()) out.add("literal" to " "); out.addAll(num) }
                    else { out.addAll(num); out.add("literal" to " "); out.add("currency" to sy) }
                    if (accounting) out.add("literal" to ")")
                }
            }
            "percent" -> {
                out.addAll(sign); out.addAll(num)
                val spaced = f.locale.language in listOf("de", "fr", "es", "ru", "sv", "nb", "fi", "cs", "pl")
                if (spaced) out.add("literal" to " "); out.add("percentSign" to "%")
            }
            "unit" -> {
                out.addAll(sign); out.addAll(num)
                val u = f.unit!!
                val parts = u.split("-per-")
                fun name(unitName: String, plural: Boolean): String = when (f.unitDisplay) {
                    "long" -> if (unitName == "celsius") "degrees Celsius" else if (unitName == "fahrenheit") "degrees Fahrenheit" else unitName + (if (plural) "s" else "")
                    else -> unitShort[unitName] ?: unitName
                }
                val plural = !isOne(abs)
                val label = if (parts.size == 2) {
                    if (f.unitDisplay == "long") name(parts[0], plural) + " per " + parts[1]
                    else when (u) { "kilometer-per-hour" -> "km/h"; "mile-per-hour" -> "mph"; "meter-per-second" -> "m/s"; else -> (unitShort[parts[0]] ?: parts[0]) + "/" + (unitShort[parts[1]] ?: parts[1]) }
                } else name(u, plural)
                val glue = if (f.unitDisplay == "narrow" || label.startsWith("°") || label == "%") "" else " "
                if (glue.isNotEmpty()) out.add("literal" to glue)
                out.add("unit" to label)
            }
            else -> { out.addAll(sign); out.addAll(num) }
        }
        return out
    }
    private fun isOne(d: Double) = d == 1.0

    fun formatNumber(x: Double, locales: Any?, options: Any?): String {
        val r = Realm.current()
        return numberParts(makeNumFmt(r, locales, options), x).joinToString("") { it.second }
    }

    // ------------------------------------------------------------------ dates
    class DtFmt(
        val locale: Locale, val tag: String, val zone: ZoneId,
        val weekday: String?, val year: String?, val month: String?, val day: String?, val hour: String?, val minute: String?, val second: String?,
        val fsd: Int?, val tzName: String?, val hour12: Boolean?, val hourCycle: String?, val dateStyle: String?, val timeStyle: String?
    )

    fun makeDtFmt(r: Realm, locales: Any?, options: Any?, required: String, defaults: String): DtFmt {
        val (loc, tag) = resolveLocale(r, locales); val o = optsObj(r, options)
        val tzOpt = o?.get("timeZone", o)
        val zone: ZoneId = if (tzOpt == null || tzOpt === Undefined) ZoneId.systemDefault() else {
            val s = JS.toString(tzOpt)
            try { if (s.equals("utc", true) || s.equals("gmt", true) || s.equals("etc/utc", true)) ZoneId.of("UTC") else if (TZ_OFFSET.matches(s)) ZoneId.of(s.let { if (it.length == 3) "$it:00" else if (!it.contains(':')) it.substring(0, 3) + ":" + it.substring(3) else it }) else ZoneId.of(s) }
            catch (e: Exception) { throw r.rangeError("Invalid time zone specified: $s") }
        }
        val weekday = optStr(r, o, "weekday", listOf("narrow", "short", "long"))
        optStr(r, o, "era", listOf("narrow", "short", "long"))
        var year = optStr(r, o, "year", listOf("2-digit", "numeric"))
        var month = optStr(r, o, "month", listOf("2-digit", "numeric", "narrow", "short", "long"))
        var day = optStr(r, o, "day", listOf("2-digit", "numeric"))
        optStr(r, o, "dayPeriod", listOf("narrow", "short", "long"))
        var hour = optStr(r, o, "hour", listOf("2-digit", "numeric"))
        var minute = optStr(r, o, "minute", listOf("2-digit", "numeric"))
        var second = optStr(r, o, "second", listOf("2-digit", "numeric"))
        val fsd = optInt(r, o, "fractionalSecondDigits", 1, 3, null)
        val tzName = optStr(r, o, "timeZoneName", listOf("short", "long", "shortOffset", "longOffset", "shortGeneric", "longGeneric"))
        val hour12 = optBool(o, "hour12")
        val hourCycle = optStr(r, o, "hourCycle", listOf("h11", "h12", "h23", "h24"))
        val dateStyle = optStr(r, o, "dateStyle", listOf("full", "long", "medium", "short"))
        val timeStyle = optStr(r, o, "timeStyle", listOf("full", "long", "medium", "short"))
        if ((dateStyle != null || timeStyle != null) && (weekday != null || year != null || month != null || day != null || hour != null || minute != null || second != null || fsd != null || tzName != null))
            throw r.typeError("Can't set option ${listOf("weekday" to weekday, "year" to year, "month" to month, "day" to day, "hour" to hour, "minute" to minute, "second" to second, "timeZoneName" to tzName).first { it.second != null }.first} when ${if (dateStyle != null) "dateStyle" else "timeStyle"} is used")
        if (dateStyle == null && timeStyle == null) {
            var need = true
            if ((required == "date" || required == "any") && (weekday != null || year != null || month != null || day != null)) need = false
            if ((required == "time" || required == "any") && (hour != null || minute != null || second != null || fsd != null)) need = false
            if (need && (defaults == "date" || defaults == "all")) { year = "numeric"; month = "numeric"; day = "numeric" }
            if (need && (defaults == "time" || defaults == "all")) { hour = "numeric"; minute = "numeric"; second = "numeric" }
        }
        return DtFmt(loc, tag, zone, weekday, year, month, day, hour, minute, second, fsd, tzName, hour12, hourCycle, dateStyle, timeStyle)
    }

    private fun uses12h(f: DtFmt): Boolean {
        f.hour12?.let { return it }
        f.hourCycle?.let { return it == "h11" || it == "h12" }
        return try { DateTimeFormatterBuilder.getLocalizedDateTimePattern(null, FormatStyle.SHORT, IsoChronology.INSTANCE, f.locale).let { it.contains('h') || it.contains('a') || it.contains('K') } } catch (e: Exception) { f.locale.language == "en" }
    }

    private fun clean(s: String) = s.replace(' ', ' ')

    fun dateParts(f: DtFmt, tv: Double): Parts {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(tv.toLong()), f.zone)
        if (f.dateStyle != null || f.timeStyle != null) {
            fun st(s: String?) = when (s) { "full" -> FormatStyle.FULL; "long" -> FormatStyle.LONG; "medium" -> FormatStyle.MEDIUM; "short" -> FormatStyle.SHORT; else -> null }
            var pat = DateTimeFormatterBuilder.getLocalizedDateTimePattern(st(f.dateStyle), st(f.timeStyle), IsoChronology.INSTANCE, f.locale)
            if (f.hour12 != null || f.hourCycle != null) {
                val want12 = uses12h(f)
                val has12 = pat.contains('h') || pat.contains('K')
                if (has12 && !want12) pat = pat.replace(AM_PM, "").replace('h', 'H').replace('K', 'H')
                else if (!has12 && want12) pat = pat.replace('H', 'h').replace('k', 'h') + " a"
            }
            return listOf("literal" to clean(DateTimeFormatter.ofPattern(pat, f.locale).format(zdt)))
        }
        val loc = f.locale; val lang = loc.language; val region = loc.country
        val out = ArrayList<Pair<String, String>>()
        fun lit(s: String) { if (s.isNotEmpty()) out.add("literal" to s) }
        fun pad2(n: Int) = if (n < 10) "0$n" else n.toString()

        val hasDate = f.weekday != null || f.year != null || f.month != null || f.day != null
        val hasTime = f.hour != null || f.minute != null || f.second != null || f.fsd != null
        val yearStr = f.year?.let { if (it == "2-digit") pad2(zdt.year % 100) else zdt.year.toString() }
        val textMonth = f.month == "long" || f.month == "short" || f.month == "narrow"
        val fam = when {
            lang == "en" && (region == "US" || region == "" || region == "PH") -> "mdy"
            lang in listOf("ja", "zh", "ko", "hu", "lt") || (lang == "sv") || (lang == "en" && region == "CA") -> "ymd"
            else -> "dmy"
        }
        val padNumeric = (lang == "en" && fam == "dmy") || lang in listOf("fr", "pt", "ru", "sv", "pl", "tr", "en") && fam != "mdy" || (lang == "en" && region == "CA")
        val sep = when { lang in listOf("de", "ru", "pl", "tr", "fi", "nb", "da", "cs", "uk") -> "."; lang == "nl" -> "-"; lang == "sv" || (lang == "en" && region == "CA") -> "-"; lang == "ko" -> ". "; else -> "/" }
        fun monthName(style: TextStyle) = Month.of(zdt.monthValue).getDisplayName(style, loc)
        fun dayStr(): String? = f.day?.let { if (it == "2-digit" || (padNumeric && !textMonth)) pad2(zdt.dayOfMonth) else zdt.dayOfMonth.toString() }
        val monthStr: String? = f.month?.let {
            when (it) {
                "long" -> monthName(if (f.day != null) TextStyle.FULL else TextStyle.FULL_STANDALONE)
                "short" -> monthName(if (f.day != null) TextStyle.SHORT else TextStyle.SHORT_STANDALONE)
                "narrow" -> monthName(TextStyle.NARROW)
                "2-digit" -> pad2(zdt.monthValue)
                else -> if (padNumeric && f.day != null) pad2(zdt.monthValue) else zdt.monthValue.toString()
            }
        }
        val wdStr: String? = f.weekday?.let { DayOfWeek.of(zdt.dayOfWeek.value).getDisplayName(when (it) { "long" -> TextStyle.FULL; "short" -> TextStyle.SHORT; else -> TextStyle.NARROW }, loc) }

        if (hasDate) {
            if (textMonth) {
                when {
                    lang in listOf("ja", "zh") -> {
                        yearStr?.let { out.add("year" to it); lit("年") }; monthStr?.let { out.add("month" to Month.of(zdt.monthValue).value.toString()); lit("月") }
                        dayStr()?.let { out.add("day" to it); lit("日") }; wdStr?.let { out.add("weekday" to it) }
                    }
                    lang == "ko" -> {
                        yearStr?.let { out.add("year" to it); lit("년 ") }; monthStr?.let { out.add("month" to zdt.monthValue.toString()); lit("월 ") }
                        dayStr()?.let { out.add("day" to it); lit("일 ") }; wdStr?.let { out.add("weekday" to it) }
                    }
                    fam == "mdy" -> {
                        wdStr?.let { out.add("weekday" to it); if (monthStr != null || f.day != null || yearStr != null) lit(", ") }
                        monthStr?.let { out.add("month" to it) }
                        dayStr()?.let { if (monthStr != null) lit(" "); out.add("day" to it) }
                        yearStr?.let { if (monthStr != null || f.day != null) lit(if (f.day != null) ", " else " "); out.add("year" to it) }
                    }
                    else -> {
                        val withDe = lang == "es" || lang == "pt"
                        wdStr?.let { out.add("weekday" to it); if (lang in listOf("de", "es", "pt", "ru", "pl")) lit(", ") else if (monthStr != null || f.day != null) lit(" ") }
                        dayStr()?.let { out.add("day" to it); if (lang == "de") lit(". ") else if (monthStr != null) lit(if (withDe) " de " else " ") }
                        monthStr?.let { out.add("month" to it) }
                        yearStr?.let { lit(if (withDe && (monthStr != null)) " de " else " "); out.add("year" to it) }
                    }
                }
            } else {
                val order = when (fam) { "mdy" -> listOf("month" to monthStr, "day" to dayStr(), "year" to yearStr); "ymd" -> listOf("year" to yearStr, "month" to monthStr, "day" to dayStr()); else -> listOf("day" to dayStr(), "month" to monthStr, "year" to yearStr) }
                if (wdStr != null) { out.add("weekday" to wdStr); if (order.any { it.second != null }) lit(", ") }
                var first = true
                for ((k, v) in order) if (v != null) { if (!first) lit(sep); out.add(k to v); first = false }
                if (lang == "ko" && !first) lit(".")
            }
        }

        if (hasTime) {
            if (hasDate) lit(if (lang in listOf("fr", "ja", "zh", "ko", "sv")) " " else ", ")
            val h12 = uses12h(f)
            var hv = zdt.hour
            if (h12) { hv %= 12; if (hv == 0 && f.hourCycle != "h11") hv = 12 }
            else if (f.hourCycle == "h24" && hv == 0) hv = 24
            if (f.hour != null) out.add("hour" to (if (f.hour == "2-digit" || (!h12 && lang !in listOf("ja", "zh", "en") || (!h12 && lang == "en" && f.hour12 != null)) ) pad2(hv) else hv.toString()).let { s -> if (!h12 && f.hour == "numeric" && lang == "en" && f.hour12 == null && region != "US") pad2(hv) else s })
            if (f.minute != null) { if (f.hour != null) lit(":"); out.add("minute" to (if (f.hour != null || f.minute == "2-digit" || f.second != null) pad2(zdt.minute) else zdt.minute.toString())) }
            if (f.second != null) { if (f.hour != null || f.minute != null) lit(":"); out.add("second" to (if (f.hour != null || f.minute != null || f.second == "2-digit") pad2(zdt.second) else zdt.second.toString())) }
            if (f.fsd != null) { if (f.second != null) lit("."); out.add("fractionalSecond" to (zdt.nano / 1_000_000).toString().padStart(3, '0').substring(0, f.fsd)) }
            if (h12 && f.hour != null) { lit(" "); out.add("dayPeriod" to clean(DateTimeFormatter.ofPattern("a", loc).format(zdt))) }
        }
        if (f.tzName != null) {
            if (out.isNotEmpty()) lit(if (hasTime) " " else ", ")
            val isUtc = f.zone.id == "UTC" || f.zone.id == "Z" || f.zone.id == "GMT" || f.zone.id == "Etc/UTC"
            val name = when (f.tzName) {
                "long" -> if (isUtc) "Coordinated Universal Time" else DateTimeFormatter.ofPattern("zzzz", loc).format(zdt)
                "shortOffset", "longOffset" -> { val off = zdt.offset.totalSeconds; if (off == 0) "GMT" else "GMT" + (if (off < 0) "-" else "+") + Math.abs(off) / 3600 + (if (Math.abs(off) % 3600 != 0) ":" + pad2(Math.abs(off) % 3600 / 60) else "") }
                else -> if (isUtc) "UTC" else DateTimeFormatter.ofPattern("z", loc).format(zdt)
            }
            out.add("timeZoneName" to name)
        }
        return out.map { it.first to clean(it.second) }
    }

    fun formatDate(tv: Double, locales: Any?, options: Any?, kind: String): String {
        val r = Realm.current()
        if (tv.isNaN()) return "Invalid Date"
        val f = when (kind) { "date" -> makeDtFmt(r, locales, options, "date", "date"); "time" -> makeDtFmt(r, locales, options, "time", "time"); else -> makeDtFmt(r, locales, options, "any", "all") }
        return dateParts(f, tv).joinToString("") { it.second }
    }

    // ------------------------------------------------------------------ plural rules
    fun pluralCategory(lang: String, n: Double, ordinal: Boolean, hasFraction: Boolean = false): String {
        val i = Math.abs(n).toLong(); val isInt = n == Math.floor(n)
        if (ordinal) {
            if (lang != "en") return "other"
            val m10 = i % 10; val m100 = i % 100
            return when { m10 == 1L && m100 != 11L -> "one"; m10 == 2L && m100 != 12L -> "two"; m10 == 3L && m100 != 13L -> "few"; else -> "other" }
        }
        return when (lang) {
            "ja", "zh", "ko", "vi", "th", "id", "ms" -> "other"
            "fr", "pt" -> if (i == 0L || i == 1L) "one" else "other"
            "ru", "uk" -> { val m10 = i % 10; val m100 = i % 100; if (!isInt) "other" else if (m10 == 1L && m100 != 11L) "one" else if (m10 in 2..4 && m100 !in 12..14) "few" else "many" }
            "pl" -> { val m10 = i % 10; val m100 = i % 100; if (!isInt) "other" else if (i == 1L) "one" else if (m10 in 2..4 && m100 !in 12..14) "few" else "many" }
            "ar" -> when { n == 0.0 -> "zero"; n == 1.0 -> "one"; n == 2.0 -> "two"; i % 100 in 3..10 -> "few"; i % 100 in 11..99 -> "many"; else -> "other" }
            else -> if (n == 1.0) "one" else "other"
        }
    }

    // ------------------------------------------------------------------ collator
    class CollState(val locale: Locale, val tag: String, val usage: String, val sensitivity: String, val numeric: Boolean, val caseFirst: String, val ignorePunct: Boolean) {
        val coll: java.text.Collator = java.text.Collator.getInstance(locale).also { it.strength = if (sensitivity == "base") java.text.Collator.PRIMARY else if (sensitivity == "accent") java.text.Collator.SECONDARY else java.text.Collator.TERTIARY; it.decomposition = java.text.Collator.CANONICAL_DECOMPOSITION }
        fun compare(a0: String, b0: String): Int {
            var a = a0; var b = b0
            if (ignorePunct) { a = a.filter { it.isLetterOrDigit() || it.isWhitespace() }; b = b.filter { it.isLetterOrDigit() || it.isWhitespace() } }
            if (!numeric) return Integer.signum(coll.compare(a, b))
            val ra = NUM_RUNS.findAll(a).map { it.value }.toList(); val rb = NUM_RUNS.findAll(b).map { it.value }.toList()
            for (k in 0 until minOf(ra.size, rb.size)) {
                val x = ra[k]; val y = rb[k]
                val c = if (x[0].isDigit() && y[0].isDigit()) BigInteger(x).compareTo(BigInteger(y)) else Integer.signum(coll.compare(x, y))
                if (c != 0) return c
            }
            return Integer.signum(ra.size - rb.size)
        }
    }

    // ------------------------------------------------------------------ install
    fun install(r: Realm) = with(r) {
        val intl = JSObject(objectProto)
        global.defineData("Intl", intl, PWC)
        intl.defineData(symToStringTag, "Intl", PC)
        method(intl, "getCanonicalLocales", 1) { _, a, _ -> newArray(localeList(r, a.arg(0))) }
        method(intl, "supportedValuesOf", 1) { _, a, _ ->
            when (JS.toString(a.arg(0))) {
                "timeZone" -> newArray(ZoneId.getAvailableZoneIds().filter { it.contains('/') && !it.startsWith("Etc/") && !it.startsWith("SystemV/") }.sorted())
                "currency" -> newArray(java.util.Currency.getAvailableCurrencies().map { it.currencyCode }.sorted())
                "calendar" -> newArray(listOf("gregory", "iso8601")); "numberingSystem" -> newArray(listOf("latn"))
                "collation" -> newArray(listOf("default")); "unit" -> newArray(unitShort.keys.sorted())
                else -> throw rangeError("Invalid key : ${JS.toString(a.arg(0))}")
            }
        }

        fun service(name: String, len: Int, create: (Any?, Any?) -> Any, protoSetup: (JSObject) -> Unit): JSObject {
            val proto = JSObject(objectProto)
            val c = nativeCtor(name, len) { _, a, nt -> JSIntlObj(if (nt != null) protoFromCtor(nt, proto) else proto, name, create(a.arg(0), a.arg(1))) }
            c.defineData("prototype", proto, 0); proto.defineData("constructor", c, PWC)
            intl.defineData(name, c, PWC)
            proto.defineData(symToStringTag, "Intl.$name", PC)
            method(c, "supportedLocalesOf", 1) { _, a, _ -> newArray(localeList(r, a.arg(0))) }
            protoSetup(proto)
            return c
        }
        fun self(t: Any?, kind: String): JSIntlObj = (t as? JSIntlObj)?.takeIf { it.kind == kind } ?: throw typeError("Method Intl.$kind.prototype method called on incompatible receiver ${JS.toStringSafe(t)}")
        fun partsArray(p: Parts): JSObject = newArray(p.map { (k, v) -> val o = JSObject(objectProto); o.put("type", k); o.put("value", v); o })
        fun boundGetter(proto: JSObject, kind: String, name: String, impl: (JSIntlObj, Array<Any?>) -> Any?) {
            getter(proto, name) { t, _, _ ->
                val o = self(t, kind)
                o.bound ?: native("", 1) { _, a, _ -> impl(o, a) }.also { o.bound = it }
            }
        }

        // ---- NumberFormat
        service("NumberFormat", 0, { l, o -> makeNumFmt(r, l, o) }) { p ->
            fun nf(o: JSIntlObj) = o.state as NumFmt
            fun numArg(v: Any?): Double = when (val n = JS.toNumeric(v)) { is BigInteger -> n.toDouble(); else -> n as Double }
            boundGetter(p, "NumberFormat", "format") { o, a -> numberParts(nf(o), numArg(a.arg(0))).joinToString("") { it.second } }
            method(p, "formatToParts", 1) { t, a, _ -> partsArray(numberParts(nf(self(t, "NumberFormat")), numArg(a.arg(0)))) }
            method(p, "formatRange", 2) { t, a, _ -> val f = nf(self(t, "NumberFormat")); numberParts(f, numArg(a.arg(0))).joinToString("") { it.second } + "–" + numberParts(f, numArg(a.arg(1))).joinToString("") { it.second } }
            method(p, "resolvedOptions", 0) { t, _, _ ->
                val f = nf(self(t, "NumberFormat")); val o = JSObject(objectProto)
                o.put("locale", f.tag); o.put("numberingSystem", "latn"); o.put("style", f.style)
                if (f.style == "currency") { o.put("currency", f.currency); o.put("currencyDisplay", f.currencyDisplay); o.put("currencySign", f.currencySign) }
                if (f.style == "unit") { o.put("unit", f.unit); o.put("unitDisplay", f.unitDisplay) }
                o.put("minimumIntegerDigits", f.minInt.toDouble())
                if (f.useSig) { o.put("minimumSignificantDigits", f.minSig.toDouble()); o.put("maximumSignificantDigits", f.maxSig.toDouble()) }
                else { o.put("minimumFractionDigits", f.minFrac.toDouble()); o.put("maximumFractionDigits", (if (f.maxFrac < 0) 0 else f.maxFrac).toDouble()) }
                o.put("useGrouping", if (f.grouping == "false") false else f.grouping); o.put("notation", f.notation)
                if (f.notation == "compact") o.put("compactDisplay", f.compactDisplay)
                o.put("signDisplay", f.signDisplay); o.put("roundingMode", "halfExpand"); o.put("roundingIncrement", 1.0); o.put("roundingPriority", "auto"); o.put("trailingZeroDisplay", "auto")
                o
            }
        }

        // ---- DateTimeFormat
        service("DateTimeFormat", 0, { l, o -> makeDtFmt(r, l, o, "any", "date") }) { p ->
            fun df(o: JSIntlObj) = o.state as DtFmt
            fun tv(v: Any?): Double { val d = if (v === Undefined) System.currentTimeMillis().toDouble() else if (v is JSObject && v.className == "Date") JS.toNumber(v) else JS.toNumber(v); if (d.isNaN() || Math.abs(d) > 8.64e15) throw rangeError("Invalid time value"); return d }
            boundGetter(p, "DateTimeFormat", "format") { o, a -> dateParts(df(o), tv(a.arg(0))).joinToString("") { it.second } }
            method(p, "formatToParts", 1) { t, a, _ -> partsArray(dateParts(df(self(t, "DateTimeFormat")), tv(a.arg(0)))) }
            method(p, "formatRange", 2) { t, a, _ -> val f = df(self(t, "DateTimeFormat")); dateParts(f, tv(a.arg(0))).joinToString("") { it.second } + " – " + dateParts(f, tv(a.arg(1))).joinToString("") { it.second } }
            method(p, "resolvedOptions", 0) { t, _, _ ->
                val f = df(self(t, "DateTimeFormat")); val o = JSObject(objectProto)
                o.put("locale", f.tag); o.put("calendar", "gregory"); o.put("numberingSystem", "latn"); o.put("timeZone", f.zone.id.let { if (it == "Z") "UTC" else it })
                if (f.hour != null || f.timeStyle != null) { val h12 = uses12h(f); o.put("hourCycle", f.hourCycle ?: if (h12) "h12" else "h23"); o.put("hour12", h12) }
                f.weekday?.let { o.put("weekday", it) }; f.year?.let { o.put("year", it) }; f.month?.let { o.put("month", it) }; f.day?.let { o.put("day", it) }
                f.hour?.let { o.put("hour", it) }; f.minute?.let { o.put("minute", it) }; f.second?.let { o.put("second", it) }
                f.fsd?.let { o.put("fractionalSecondDigits", it.toDouble()) }; f.tzName?.let { o.put("timeZoneName", it) }
                f.dateStyle?.let { o.put("dateStyle", it) }; f.timeStyle?.let { o.put("timeStyle", it) }
                o
            }
        }

        // ---- Collator
        service("Collator", 0, { l, op ->
            val (loc, tag) = resolveLocale(r, l); val o = optsObj(r, op)
            CollState(loc, tag, optStr(r, o, "usage", listOf("sort", "search"), "sort")!!, optStr(r, o, "sensitivity", listOf("base", "accent", "case", "variant"), "variant")!!,
                optBool(o, "numeric") ?: false, optStr(r, o, "caseFirst", listOf("upper", "lower", "false"), "false")!!, optBool(o, "ignorePunctuation") ?: false)
        }) { p ->
            boundGetter(p, "Collator", "compare") { o, a -> (o.state as CollState).compare(JS.toString(a.arg(0)), JS.toString(a.arg(1))).toDouble() }
            method(p, "resolvedOptions", 0) { t, _, _ ->
                val c = self(t, "Collator").state as CollState; val o = JSObject(objectProto)
                o.put("locale", c.tag); o.put("usage", c.usage); o.put("sensitivity", c.sensitivity); o.put("ignorePunctuation", c.ignorePunct); o.put("collation", "default"); o.put("numeric", c.numeric); o.put("caseFirst", c.caseFirst); o
            }
        }

        // ---- PluralRules
        class PluralState(val lang: String, val tag: String, val type: String)
        service("PluralRules", 0, { l, op ->
            val (loc, tag) = resolveLocale(r, l); PluralState(loc.language, tag, optStr(r, optsObj(r, op), "type", listOf("cardinal", "ordinal"), "cardinal")!!)
        }) { p ->
            method(p, "select", 1) { t, a, _ -> val s = self(t, "PluralRules").state as PluralState; pluralCategory(s.lang, JS.toNumber(a.arg(0)), s.type == "ordinal") }
            method(p, "resolvedOptions", 0) { t, _, _ ->
                val s = self(t, "PluralRules").state as PluralState; val o = JSObject(objectProto)
                o.put("locale", s.tag); o.put("type", s.type)
                o.put("pluralCategories", newArray(if (s.type == "ordinal" && s.lang == "en") listOf("few", "one", "two", "other") else if (s.lang in listOf("ja", "zh", "ko")) listOf("other") else listOf("one", "other"))); o
            }
        }

        // ---- RelativeTimeFormat
        class RtfState(val tag: String, val style: String, val numeric: String)
        service("RelativeTimeFormat", 0, { l, op ->
            val (_, tag) = resolveLocale(r, l); val o = optsObj(r, op)
            RtfState(tag, optStr(r, o, "style", listOf("long", "short", "narrow"), "long")!!, optStr(r, o, "numeric", listOf("always", "auto"), "always")!!)
        }) { p ->
            fun rtf(t: Any?, v: Any?, u: Any?, wantParts: Boolean): Any? {
                val s = self(t, "RelativeTimeFormat").state as RtfState
                val value = JS.toNumber(v); if (!value.isFinite()) throw rangeError("Value need to be finite number for Intl.RelativeTimeFormat.prototype.format()")
                var unit = JS.toString(u).removeSuffix("s")
                if (unit !in listOf("second", "minute", "hour", "day", "week", "month", "quarter", "year")) throw rangeError("Invalid unit argument for format() '${JS.toString(u)}'")
                if (s.numeric == "auto") {
                    val special: String? = when (unit) {
                        "second" -> if (value == 0.0) "now" else null
                        "day" -> when (value) { 0.0 -> "today"; 1.0 -> "tomorrow"; -1.0 -> "yesterday"; else -> null }
                        else -> when (value) { 0.0 -> "this $unit"; 1.0 -> "next $unit"; -1.0 -> "last $unit"; else -> null }
                    }
                    if (special != null) return if (wantParts) partsArray(listOf("literal" to special)) else special
                }
                val abs = Math.abs(value)
                val numStr = numberParts(makeNumFmt(r, s.tag, Undefined), abs)
                val short = s.style != "long"
                val label = if (short) when (unit) { "second" -> "sec."; "minute" -> "min."; "hour" -> "hr."; "day" -> if (abs == 1.0) "day" else "days"; "week" -> "wk."; "month" -> "mo."; "quarter" -> if (abs == 1.0) "qtr." else "qtrs."; else -> "yr." }
                    else if (abs == 1.0) unit else unit + "s"
                val past = value < 0 || (value == 0.0 && 1.0 / value < 0)
                val parts = ArrayList<Pair<String, String>>()
                if (!past) parts.add("literal" to "in ")
                numStr.forEach { parts.add(it.first to it.second) }
                parts.add("literal" to (" $label" + if (past) " ago" else ""))
                return if (wantParts) partsArray(parts.map { if (it.first == "literal") it else it }) else parts.joinToString("") { it.second }
            }
            method(p, "format", 2) { t, a, _ -> rtf(t, a.arg(0), a.arg(1), false) }
            method(p, "formatToParts", 2) { t, a, _ -> rtf(t, a.arg(0), a.arg(1), true) }
            method(p, "resolvedOptions", 0) { t, _, _ -> val s = self(t, "RelativeTimeFormat").state as RtfState; val o = JSObject(objectProto); o.put("locale", s.tag); o.put("style", s.style); o.put("numeric", s.numeric); o.put("numberingSystem", "latn"); o }
        }

        // ---- ListFormat
        class ListState(val lang: String, val tag: String, val type: String, val style: String)
        service("ListFormat", 0, { l, op ->
            val (loc, tag) = resolveLocale(r, l); val o = optsObj(r, op)
            ListState(loc.language, tag, optStr(r, o, "type", listOf("conjunction", "disjunction", "unit"), "conjunction")!!, optStr(r, o, "style", listOf("long", "short", "narrow"), "long")!!)
        }) { p ->
            fun items(v: Any?): List<String> { val l = ArrayList<String>(); if (v !== Undefined) vm.iterate(v) { if (it !is String) throw typeError("Iterable yielded ${JS.toStringSafe(it)} which is not a string"); l.add(it); true }; return l }
            fun listParts(s: ListState, l: List<String>): Parts {
                val word = when (s.type) { "disjunction" -> when (s.lang) { "de" -> "oder"; "fr" -> "ou"; "es" -> "o"; "it" -> "o"; "pt" -> "ou"; "nl" -> "of"; else -> "or" }
                    else -> when (s.lang) { "de" -> "und"; "fr" -> "et"; "es" -> "y"; "it" -> "e"; "pt" -> "e"; "nl" -> "en"; else -> if (s.style == "long" || s.type != "conjunction") "and" else if (s.style == "short") "&" else "" } }
                val oxford = s.lang == "en"
                val out = ArrayList<Pair<String, String>>()
                for ((i, it) in l.withIndex()) {
                    if (i > 0) {
                        val last = i == l.size - 1
                        val sepText = if (s.type == "unit") (if (s.style == "narrow") " " else ", ")
                            else if (!last) ", " else if (word.isEmpty()) ", " else if (l.size == 2) " $word " else (if (oxford) ", $word " else " $word ")
                        out.add("literal" to sepText)
                    }
                    out.add("element" to it)
                }
                return out
            }
            method(p, "format", 1) { t, a, _ -> listParts(self(t, "ListFormat").state as ListState, items(a.arg(0))).joinToString("") { it.second } }
            method(p, "formatToParts", 1) { t, a, _ -> partsArray(listParts(self(t, "ListFormat").state as ListState, items(a.arg(0)))) }
            method(p, "resolvedOptions", 0) { t, _, _ -> val s = self(t, "ListFormat").state as ListState; val o = JSObject(objectProto); o.put("locale", s.tag); o.put("type", s.type); o.put("style", s.style); o }
        }

        // ---- Segmenter
        class SegState(val locale: Locale, val tag: String, val granularity: String)
        service("Segmenter", 0, { l, op ->
            val (loc, tag) = resolveLocale(r, l); SegState(loc, tag, optStr(r, optsObj(r, op), "granularity", listOf("grapheme", "word", "sentence"), "grapheme")!!)
        }) { p ->
            method(p, "segment", 1) { t, a, _ ->
                val s = self(t, "Segmenter").state as SegState; val str = JS.toString(a.arg(0))
                val bi = when (s.granularity) { "word" -> java.text.BreakIterator.getWordInstance(s.locale); "sentence" -> java.text.BreakIterator.getSentenceInstance(s.locale); else -> java.text.BreakIterator.getCharacterInstance(s.locale) }
                bi.setText(str)
                val segs = ArrayList<JSObject>()
                var start = bi.first(); var end = bi.next()
                while (end != java.text.BreakIterator.DONE) {
                    val o = JSObject(objectProto); val seg = str.substring(start, end)
                    o.put("segment", seg); o.put("index", start.toDouble()); o.put("input", str)
                    if (s.granularity == "word") o.put("isWordLike", seg.any { it.isLetterOrDigit() })
                    segs.add(o); start = end; end = bi.next()
                }
                val res = JSObject(objectProto)
                res.defineData(symIterator, native("[Symbol.iterator]", 0) { _, _, _ -> call(arrayValuesFn, newArray(segs), emptyArray()) }, PWC)
                method(res, "containing", 1) { _, aa, _ -> val i = JS.toIntegerOrInfinity(aa.arg(0)); segs.firstOrNull { val st = (it.get("index") as Double); i >= st && i < st + (it.get("segment") as String).length } ?: Undefined }
                res
            }
            method(p, "resolvedOptions", 0) { t, _, _ -> val s = self(t, "Segmenter").state as SegState; val o = JSObject(objectProto); o.put("locale", s.tag); o.put("granularity", s.granularity); o }
        }

        // ---- DisplayNames
        class DnState(val locale: Locale, val tag: String, val type: String, val style: String)
        service("DisplayNames", 2, { l, op ->
            val (loc, tag) = resolveLocale(r, l); val o = optsObj(r, op) ?: throw typeError("Required option \"type\" is missing")
            DnState(loc, tag, optStr(r, o, "type", listOf("language", "region", "script", "currency", "calendar", "dateTimeField"))?: throw typeError("Required option \"type\" is missing"), optStr(r, o, "style", listOf("narrow", "short", "long"), "long")!!)
        }) { p ->
            method(p, "of", 1) { t, a, _ ->
                val s = self(t, "DisplayNames").state as DnState; val code = JS.toString(a.arg(0))
                when (s.type) {
                    "region" -> Locale.Builder().setRegion(code.uppercase()).build().getDisplayCountry(s.locale).ifEmpty { code }
                    "language" -> Locale.forLanguageTag(code).getDisplayName(s.locale).ifEmpty { code }
                    "script" -> Locale.Builder().setScript(code).build().getDisplayScript(s.locale).ifEmpty { code }
                    "currency" -> try { java.util.Currency.getInstance(code.uppercase()).getDisplayName(s.locale) } catch (e: Exception) { throw rangeError("Invalid argument for DisplayNames.of: $code") }
                    else -> code
                }
            }
            method(p, "resolvedOptions", 0) { t, _, _ -> val s = self(t, "DisplayNames").state as DnState; val o = JSObject(objectProto); o.put("locale", s.tag); o.put("style", s.style); o.put("type", s.type); o.put("fallback", "code"); o }
        }

        // ---- Locale
        class LocState(val loc: Locale, val tag: String)
        service("Locale", 1, { l, _ ->
            if (l !is String && l !is JSIntlObj) throw typeError("First argument to Intl.Locale constructor can't be empty or missing")
            val tag = if (l is JSIntlObj) (l.state as LocState).tag else l as String
            if (!tagRe.matches(tag)) throw rangeError("Incorrect locale information provided")
            val loc = Locale.forLanguageTag(tag); LocState(loc, loc.toLanguageTag())
        }) { p ->
            fun ls(t: Any?) = self(t, "Locale").state as LocState
            getter(p, "language") { t, _, _ -> ls(t).loc.language }
            getter(p, "region") { t, _, _ -> ls(t).loc.country.ifEmpty { null } ?: Undefined }
            getter(p, "script") { t, _, _ -> ls(t).loc.script.ifEmpty { null } ?: Undefined }
            getter(p, "baseName") { t, _, _ -> ls(t).tag.replace(UNICODE_EXT, "") }
            method(p, "toString", 0) { t, _, _ -> ls(t).tag }
            method(p, "maximize", 0) { t, _, _ -> t }
            method(p, "minimize", 0) { t, _, _ -> t }
        }
    }
}

private val UNICODE_EXT = Regex("-u-.*$")

private val CURRENCY_CODE = Regex("^[A-Za-z]{3}$")

private val TZ_OFFSET = Regex("^[+-]\\d\\d(:?\\d\\d)?$")

private val AM_PM = Regex("\\s*a")

private val NUM_RUNS = Regex("\\d+|\\D+")
