package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.js.*
import app.palladium.engine.net.WhatwgUrl
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import app.palladium.engine.net.StorageArea
import app.palladium.engine.net.WebStorage

private class ParamsObj(proto: JSObject?) : JSObject(proto) {
    val list = ArrayList<Pair<String, String>>()
    var onChange: (() -> Unit)? = null
    override val className get() = "URLSearchParams"
    fun serialize(): String { val sb = StringBuilder(); for ((i, p) in list.withIndex()) { if (i > 0) sb.append('&'); formEncode(sb, p.first); sb.append('='); formEncode(sb, p.second) }; return sb.toString() }
    fun parse(q: String) {
        list.clear()
        for (part in q.removePrefix("?").split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val name = if (eq < 0) part else part.substring(0, eq); val value = if (eq < 0) "" else part.substring(eq + 1)
            list.add(formDecode(name) to formDecode(value))
        }
    }
    companion object {
        /** application/x-www-form-urlencoded byte serializer: a-z A-Z 0-9 `*-._` stay, space is `+`, the rest of the UTF-8 bytes are `%XX`. */
        fun formEncode(sb: StringBuilder, s: String) {
            val clean = StringBuilder(s.length)
            var i = 0
            while (i < s.length) { val c = s[i]
                if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { clean.append(c).append(s[i + 1]); i += 2 }
                else { clean.append(if (Character.isSurrogate(c)) '\uFFFD' else c); i++ } }
            for (b in clean.toString().toByteArray(Charsets.UTF_8)) {
                val v = b.toInt() and 0xFF; val ch = v.toChar()
                if (v < 128 && (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '*' || ch == '-' || ch == '.' || ch == '_')) sb.append(ch)
                else if (v == 0x20) sb.append('+')
                else sb.append('%').append("0123456789ABCDEF"[v shr 4]).append("0123456789ABCDEF"[v and 15])
            }
        }
        fun formDecode(s: String): String = String(WhatwgUrl.percentDecodeBytes(s.replace('+', ' ')), Charsets.UTF_8)
    }
}

/** The `URL` object: a [WhatwgUrl] plus the `searchParams` object linked to its query. */
private class UrlObj(proto: JSObject?, var url: WhatwgUrl) : JSObject(proto) {
    var params: ParamsObj? = null
    override val className get() = "URL"
}

/** A Storage object: its keys are the area's keys, except that what the prototype has (getItem, length, ...) wins, as on the web. */
private class StorageObj(proto: JSObject?, val area: StorageArea, val quota: (String) -> JSException) : JSObject(proto) {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    override val className get() = "Storage"
    private fun named(key: Any): Boolean = key is String && getProto()?.hasProperty(key) != true
    override fun getOwnProperty(key: Any): Prop? = if (named(key)) area.get(key as String)?.let { Prop(it, PWEC) } else super.getOwnProperty(key)
    override fun get(key: Any, receiver: Any?): Any? = if (named(key)) area.get(key as String) ?: Undefined else super.get(key, receiver)
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        if (!named(key)) return super.set(key, value, receiver)
        if (!area.set(key as String, JS.toString(value))) throw quota(key)
        return true
    }
    override fun hasProperty(key: Any): Boolean = (named(key) && area.has(key as String)) || super.hasProperty(key)
    override fun delete(key: Any): Boolean { if (named(key)) { area.remove(key as String); return true }; return super.delete(key) }
    override fun ownKeys(): List<Any> = area.keys()
}

/** Window-level Web APIs that need no page access: URL, URLSearchParams, Image, storage, media queries, observers, base64, performance. */
object WebApis {
    /** [local] and [session] are the page's `localStorage` and `sessionStorage` stores (by origin); the defaults are private to this page. */
    fun install(r: Realm, doc: Document, host: DomBindings.Host, local: WebStorage = WebStorage(), session: WebStorage = WebStorage()) = with(r) {
        fun str(v: Any?) = JS.toStringSafe(v)
        val g = global

        // ---- URLSearchParams
        val spProto = JSObject(objectProto)
        fun sp(t: Any?) = t as? ParamsObj ?: throw typeError("Illegal invocation")
        fun fill(p: ParamsObj, init: Any?) {
            when {
                init === Undefined || init === JSNull -> {}
                init is ParamsObj -> p.list.addAll(init.list)
                init is JSObject -> {
                    val itf = init.get(symIterator, init)
                    if (itf !== Undefined && itf !== JSNull) {
                        vm.iterate(init) { pair ->
                            if (pair !is JSObject) throw typeError("Failed to construct 'URLSearchParams': Each query pair must be an iterable [name, value] tuple")
                            val items = ArrayList<Any?>(); vm.iterate(pair) { items.add(it); true }
                            if (items.size != 2) throw typeError("Failed to construct 'URLSearchParams': Each query pair must be an iterable [name, value] tuple")
                            p.list.add(str(items[0]) to str(items[1])); true
                        }
                    } else for (k in init.ownKeys()) if (k is String && init.isEnumerableOwn(k)) p.list.add(k to str(init.get(k, init)))
                }
                else -> p.parse(str(init))
            }
        }
        ctor("URLSearchParams", 0, spProto) { _, a, nt ->
            val p = ParamsObj(protoFromCtor(nt ?: throw typeError("Constructor URLSearchParams requires 'new'"), spProto)); fill(p, a.arg(0)); p
        }
        spProto.defineData(symToStringTag, "URLSearchParams", PC)
        fun changed(p: ParamsObj) = p.onChange?.invoke()
        fun need(a: Array<Any?>, n: Int, name: String) { if (a.size < n) throw typeError("Failed to execute '$name' on 'URLSearchParams': $n argument${if (n > 1) "s" else ""} required, but only ${a.size} present.") }
        method(spProto, "append", 2) { t, a, _ -> need(a, 2, "append"); sp(t).list.add(str(a.arg(0)) to str(a.arg(1))); changed(sp(t)); Undefined }
        method(spProto, "delete", 1) { t, a, _ ->
            need(a, 1, "delete"); val k = str(a.arg(0)); val v = if (a.size > 1 && a[1] !== Undefined) str(a[1]) else null
            sp(t).list.removeAll { it.first == k && (v == null || it.second == v) }; changed(sp(t)); Undefined
        }
        method(spProto, "get", 1) { t, a, _ -> need(a, 1, "get"); sp(t).list.firstOrNull { it.first == str(a.arg(0)) }?.second ?: JSNull }
        method(spProto, "getAll", 1) { t, a, _ -> need(a, 1, "getAll"); newArray(sp(t).list.filter { it.first == str(a.arg(0)) }.map { it.second }) }
        method(spProto, "has", 1) { t, a, _ ->
            need(a, 1, "has"); val k = str(a.arg(0)); val v = if (a.size > 1 && a[1] !== Undefined) str(a[1]) else null
            sp(t).list.any { it.first == k && (v == null || it.second == v) }
        }
        method(spProto, "set", 2) { t, a, _ ->
            need(a, 2, "set")
            val p = sp(t); val k = str(a.arg(0)); val i = p.list.indexOfFirst { it.first == k }
            if (i < 0) p.list.add(k to str(a.arg(1))) else { p.list[i] = k to str(a.arg(1)); var j = p.list.size - 1; while (j > i) { if (p.list[j].first == k) p.list.removeAt(j); j-- } }
            changed(p); Undefined
        }
        method(spProto, "sort", 0) { t, _, _ -> sp(t).list.sortWith { x, y -> x.first.compareTo(y.first) }; changed(sp(t)); Undefined }
        method(spProto, "toString", 0) { t, _, _ -> sp(t).serialize() }
        method(spProto, "forEach", 1) { t, a, _ -> val f = fnArg(a.arg(0), "forEach"); val p = sp(t); var i = 0; while (i < p.list.size) { val e = p.list[i]; call(f, a.arg(1), arrayOf(e.second, e.first, t)); i++ }; Undefined }
        fun iter(name: String, f: (Pair<String, String>) -> Any?) = method(spProto, name, 0) { t, _, _ -> val arr = newArray(sp(t).list.map(f)); call(arr.get(symIterator, arr), arr, NO_ARGS) }
        iter("keys") { it.first }; iter("values") { it.second }; iter("entries") { newArray(listOf(it.first, it.second)) }
        spProto.defineData(symIterator, spProto.get("entries", spProto), PWC)
        getter(spProto, "size") { t, _, _ -> sp(t).list.size.toDouble() }

        // ---- URL (WHATWG URL Standard, see WhatwgUrl)
        val urlProto = JSObject(objectProto)
        fun u(t: Any?) = t as? UrlObj ?: throw typeError("Illegal invocation")
        fun invalid(): Nothing = throw typeError("Failed to construct 'URL': Invalid URL")
        fun parseUrl(s: String, base: Any?): WhatwgUrl {
            val b = if (base !== Undefined) WhatwgUrl.parse(str(base), null) ?: invalid() else null
            return WhatwgUrl.parse(s, b) ?: invalid()
        }
        val urlCtor = ctor("URL", 1, urlProto) { _, a, nt ->
            if (a.isEmpty()) throw typeError("Failed to construct 'URL': 1 argument required, but only 0 present.")
            UrlObj(protoFromCtor(nt ?: throw typeError("Constructor URL requires 'new'"), urlProto), parseUrl(str(a.arg(0)), a.arg(1)))
        }
        urlProto.defineData(symToStringTag, "URL", PC)
        method(urlCtor, "canParse", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'canParse' on 'URL': 1 argument required, but only 0 present.")
            WhatwgUrl.canParse(str(a.arg(0)), if (a.arg(1) === Undefined) null else str(a.arg(1)))
        }
        method(urlCtor, "parse", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'parse' on 'URL': 1 argument required, but only 0 present.")
            val b = if (a.arg(1) === Undefined) null else (WhatwgUrl.parse(str(a.arg(1)), null) ?: return@method JSNull)
            WhatwgUrl.parse(str(a.arg(0)), b)?.let { UrlObj(urlProto, it) } ?: JSNull
        }
        fun resync(o: UrlObj) { o.params?.parse(o.url.query ?: "") }
        accessor(urlProto, "href", { t, _, _ -> u(t).url.href() }) { t, a, _ ->
            val o = u(t); o.url = WhatwgUrl.parse(str(a.arg(0)), null) ?: throw typeError("Failed to set the 'href' property on 'URL': Invalid URL"); resync(o); Undefined
        }
        accessor(urlProto, "protocol", { t, _, _ -> u(t).url.scheme + ":" }) { t, a, _ -> u(t).url.assignProtocol(str(a.arg(0))); Undefined }
        accessor(urlProto, "username", { t, _, _ -> u(t).url.username }) { t, a, _ -> u(t).url.assignUsername(str(a.arg(0))); Undefined }
        accessor(urlProto, "password", { t, _, _ -> u(t).url.password }) { t, a, _ -> u(t).url.assignPassword(str(a.arg(0))); Undefined }
        accessor(urlProto, "host", { t, _, _ -> u(t).url.let { if (it.host == null) "" else it.hostWithPort() } }) { t, a, _ -> u(t).url.assignHost(str(a.arg(0))); Undefined }
        accessor(urlProto, "hostname", { t, _, _ -> u(t).url.host ?: "" }) { t, a, _ -> u(t).url.assignHostname(str(a.arg(0))); Undefined }
        accessor(urlProto, "port", { t, _, _ -> u(t).url.port?.toString() ?: "" }) { t, a, _ -> u(t).url.assignPort(str(a.arg(0))); Undefined }
        getter(urlProto, "origin") { t, _, _ -> u(t).url.origin() }
        accessor(urlProto, "pathname", { t, _, _ -> u(t).url.pathString() }) { t, a, _ -> u(t).url.assignPathname(str(a.arg(0))); Undefined }
        accessor(urlProto, "search", { t, _, _ -> u(t).url.searchString() }) { t, a, _ -> val o = u(t); o.url.assignSearch(str(a.arg(0))); resync(o); Undefined }
        accessor(urlProto, "hash", { t, _, _ -> u(t).url.hashString() }) { t, a, _ -> u(t).url.assignHash(str(a.arg(0))); Undefined }
        getter(urlProto, "searchParams") { t, _, _ ->
            val o = u(t)
            o.params ?: ParamsObj(spProto).also { p -> p.parse(o.url.query ?: ""); p.onChange = { o.url.setQueryFromParams(p.serialize()) }; o.params = p }
        }
        method(urlProto, "toString", 0) { t, _, _ -> u(t).url.href() }
        method(urlProto, "toJSON", 0) { t, _, _ -> u(t).url.href() }

        // ---- CSS.supports / CSS.escape (the rest of the CSS namespace, such as registerProperty and the unit factories, does not exist)
        val cssObj = JSObject(objectProto)
        cssObj.defineData(symToStringTag, "CSS", PC)
        method(cssObj, "supports", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'supports' on 'CSS': 1 argument required, but only 0 present.")
            if (a.size >= 2) app.palladium.engine.css.StyleEngine.supportsCondition("(${str(a[0])}: ${str(a[1])})")
            else str(a[0]).trim().let { c -> app.palladium.engine.css.StyleEngine.supportsCondition(if (c.startsWith("(") || c.startsWith("not ") || c.startsWith("selector(")) c else "($c)") }
        }
        method(cssObj, "escape", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'escape' on 'CSS': 1 argument required, but only 0 present.")
            val v = str(a[0]); val sb = StringBuilder()
            for ((i, ch) in v.withIndex()) {
                val c = ch.code
                when {
                    c == 0 -> sb.append('\uFFFD')
                    c in 1..0x1F || c == 0x7F || (i == 0 && ch in '0'..'9') || (i == 1 && ch in '0'..'9' && v[0] == '-') -> sb.append('\\').append(Integer.toHexString(c)).append(' ')
                    i == 0 && v.length == 1 && ch == '-' -> sb.append("\\-")
                    c >= 0x80 || ch == '-' || ch == '_' || ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' -> sb.append(ch)
                    else -> sb.append('\\').append(ch)
                }
            }
            sb.toString()
        }
        g.defineData("CSS", cssObj, PWC)

        // window.reportError(e): reports like an uncaught exception (the page's error handlers, then the log), without throwing
        g.defineData("reportError", native("reportError", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'reportError' on 'Window': 1 argument required, but only 0 present.")
            reportError(a[0]); Undefined
        }, PWC)

        // ---- Image(), storage
        g.defineData("Image", nativeCtor("Image", 0) { _, a, _ ->
            val e = doc.createElement("img")
            if (a.arg(0) !== Undefined) e.setAttribute("width", str(a.arg(0)))
            if (a.arg(1) !== Undefined) e.setAttribute("height", str(a.arg(1)))
            host.wrap(e)
        }, PWC)
        // Storage: `localStorage.key = value`, `localStorage['key']`, `delete`, `Object.keys` and the methods all work on the same area
        val storageProto = JSObject(objectProto)
        fun area(t: Any?) = (t as? StorageObj)?.area ?: throw typeError("Illegal invocation")
        fun quota(key: String) = makeException(errorProto, "QuotaExceededError: Failed to execute 'setItem' on 'Storage': Setting the value of '${key.take(40)}' exceeded the quota.")
        method(storageProto, "getItem", 1) { t, a, _ -> area(t).get(str(a.arg(0))) ?: JSNull }
        method(storageProto, "setItem", 2) { t, a, _ -> val k = str(a.arg(0)); if (!area(t).set(k, str(a.arg(1)))) throw quota(k); Undefined }
        method(storageProto, "removeItem", 1) { t, a, _ -> area(t).remove(str(a.arg(0))); Undefined }
        method(storageProto, "clear", 0) { t, _, _ -> area(t).clear(); Undefined }
        method(storageProto, "key", 1) { t, a, _ -> area(t).key(JS.toNumber(a.arg(0)).toInt()) ?: JSNull }
        getter(storageProto, "length") { t, _, _ -> area(t).size().toDouble() }
        ctor("Storage", 0, storageProto) { _, _, _ -> throw typeError("Illegal constructor") }
        val origin = try { URI(doc.url).let { if (it.host != null) "${it.scheme}://${it.rawAuthority}" else doc.url } } catch (e: Exception) { doc.url }
        fun storage(a: StorageArea): JSObject = StorageObj(storageProto, a) { k -> quota(k) }
        g.defineData("localStorage", storage(local.area(origin)), PWC)
        g.defineData("sessionStorage", storage(session.area(origin)), PWC)

        // ---- viewport, media queries, performance, observers, base64
        WindowApis.install(r, doc, host)   // viewport, screen, scrolling, matchMedia and the layout observers: real values from the page's layout
        // ---- performance: the timeline (marks, measures, the navigation entry; no resource or paint entries) and the legacy `timing`
        val perf = JSObject(objectProto)
        method(perf, "now", 0) { _, _, _ -> nowMillis() }
        perf.defineData("timeOrigin", currentTimeMillis() - nowMillis(), PWEC)
        val entries = ArrayList<JSObject>()   // marks and measures in creation order
        fun entry(type: String, name: String, start: Double, duration: Double, detail: Any?): JSObject {
            val o = JSObject(objectProto)
            o.defineData("name", name, PWEC); o.defineData("entryType", type, PWEC); o.defineData("startTime", start, PWEC); o.defineData("duration", duration, PWEC)
            if (type == "mark" || type == "measure") o.defineData("detail", detail ?: JSNull, PWEC)
            method(o, "toJSON", 0) { t, _, _ -> val j = JSObject(objectProto); for (k in listOf("name", "entryType", "startTime", "duration", "detail")) (t as JSObject).getOwnProperty(k)?.let { j.defineData(k, (t).get(k, t), PWEC) }; j }
            return o
        }
        fun navigation(): JSObject {
            val now = nowMillis()
            return entry("navigation", doc.url, 0.0, now, null).also { o ->
                for ((k, v) in listOf("fetchStart" to 0.0, "domainLookupStart" to 0.0, "domainLookupEnd" to 0.0, "connectStart" to 0.0, "connectEnd" to 0.0, "requestStart" to 0.0, "responseStart" to 0.0, "responseEnd" to 0.0,
                    "domInteractive" to now, "domContentLoadedEventStart" to now, "domContentLoadedEventEnd" to now, "domComplete" to now, "loadEventStart" to now, "loadEventEnd" to now, "unloadEventStart" to 0.0, "unloadEventEnd" to 0.0, "redirectStart" to 0.0, "redirectEnd" to 0.0, "secureConnectionStart" to 0.0,
                    "transferSize" to 0.0, "encodedBodySize" to 0.0, "decodedBodySize" to 0.0, "redirectCount" to 0.0)) o.defineData(k, v, PWEC)
                o.defineData("type", "navigate", PWEC); o.defineData("initiatorType", "navigation", PWEC); o.defineData("nextHopProtocol", "", PWEC)
            }
        }
        fun all(): List<JSObject> = (listOf(navigation()) + entries).sortedBy { JS.toNumber(it.get("startTime", it)) }
        method(perf, "mark", 1) { _, a, _ ->
            val name = str(a.arg(0)); val opts = a.arg(1) as? JSObject
            val st = opts?.get("startTime", opts)?.takeIf { it !== Undefined }?.let { JS.toNumber(it) } ?: nowMillis()
            if (st < 0) throw typeError("Failed to execute 'mark' on 'Performance': '$name' cannot have a negative time stamp.")
            entry("mark", name, st, 0.0, opts?.get("detail", opts)?.takeIf { it !== Undefined }).also { entries.add(it) }
        }
        fun markTime(v: Any?, whatFor: String): Double {
            if (v is String) { val m = entries.lastOrNull { it.get("entryType", it) == "mark" && it.get("name", it) == v }; if (m != null) return JS.toNumber(m.get("startTime", m)); if (v == "navigationStart" || v == "fetchStart") return 0.0; throw makeException(errorProto, "SyntaxError: Failed to execute 'measure' on 'Performance': The mark '$v' does not exist") }
            return JS.toNumber(v)
        }
        method(perf, "measure", 1) { _, a, _ ->
            val name = str(a.arg(0)); val s1 = a.arg(1); val e1 = a.arg(2)
            var start = 0.0; var end = nowMillis(); var detail: Any? = null
            if (s1 is JSObject) {
                s1.get("start", s1).takeIf { it !== Undefined }?.let { start = markTime(it, "start") }
                s1.get("end", s1).takeIf { it !== Undefined }?.let { end = markTime(it, "end") }
                s1.get("duration", s1).takeIf { it !== Undefined }?.let { d -> val dur = JS.toNumber(d); if (s1.get("end", s1) === Undefined) end = start + dur else if (s1.get("start", s1) === Undefined) start = end - dur }
                detail = s1.get("detail", s1).takeIf { it !== Undefined }
            } else { if (s1 !== Undefined) start = markTime(s1, "start"); if (e1 !== Undefined) end = markTime(e1, "end") }
            entry("measure", name, start, end - start, detail).also { entries.add(it) }
        }
        fun clear(type: String, a: Array<Any?>) { val n = a.arg(0).takeIf { it !== Undefined }?.let { str(it) }; entries.removeAll { it.get("entryType", it) == type && (n == null || it.get("name", it) == n) } }
        method(perf, "clearMarks", 0) { _, a, _ -> clear("mark", a); Undefined }
        method(perf, "clearMeasures", 0) { _, a, _ -> clear("measure", a); Undefined }
        method(perf, "clearResourceTimings", 0) { _, _, _ -> Undefined }
        method(perf, "setResourceTimingBufferSize", 1) { _, _, _ -> Undefined }
        method(perf, "getEntries", 0) { _, _, _ -> newArray(all()) }
        method(perf, "getEntriesByType", 1) { _, a, _ -> val t = str(a.arg(0)); newArray(all().filter { it.get("entryType", it) == t }) }
        method(perf, "getEntriesByName", 1) { _, a, _ -> val n = str(a.arg(0)); val t = a.arg(1).takeIf { it !== Undefined }?.let { str(it) }; newArray(all().filter { it.get("name", it) == n && (t == null || it.get("entryType", it) == t) }) }
        // the pre-Level-2 attributes, which analytics scripts still read
        val timing = JSObject(objectProto); val t0 = currentTimeMillis() - nowMillis()
        for (k in listOf("navigationStart", "fetchStart", "domainLookupStart", "domainLookupEnd", "connectStart", "connectEnd", "requestStart", "responseStart", "responseEnd", "domLoading", "domInteractive",
            "domContentLoadedEventStart", "domContentLoadedEventEnd", "domComplete", "loadEventStart", "loadEventEnd")) getter(timing, k) { _, _, _ -> if (k == "navigationStart" || k == "fetchStart") t0 else currentTimeMillis() }
        for (k in listOf("unloadEventStart", "unloadEventEnd", "redirectStart", "redirectEnd", "secureConnectionStart")) timing.defineData(k, 0.0, PWEC)
        perf.defineData("timing", timing, PWEC)
        val nav = JSObject(objectProto); nav.defineData("type", 0.0, PWEC); nav.defineData("redirectCount", 0.0, PWEC)
        perf.defineData("navigation", nav, PWEC)
        method(perf, "toJSON", 0) { _, _, _ -> val j = JSObject(objectProto); j.defineData("timeOrigin", perf.get("timeOrigin", perf), PWEC); j }
        g.defineData("performance", perf, PWC)
        // crypto: random values for ids (uuid, nonces), from SecureRandom
        val crypto = JSObject(objectProto); val rng = java.security.SecureRandom()
        method(crypto, "getRandomValues", 1) { _, a, _ ->
            val ta = a.arg(0) as? JSTypedArray ?: throw typeError("The data argument must be an integer-type TypedArray")
            val n = ta.length * ta.kind.size
            if (n > 65536) throw makeException(errorProto, "QuotaExceededError: The ArrayBufferView's byte length ($n) exceeds the number of bytes of entropy available via this API (65536)")
            val b = ByteArray(n); rng.nextBytes(b); for (i in 0 until n) ta.buffer.bb.put(ta.byteOffset + i, b[i]); ta
        }
        method(crypto, "randomUUID", 0) { _, _, _ -> java.util.UUID.randomUUID().toString() }
        g.defineData("crypto", crypto, PWC)
        for (name in listOf("MutationObserver", "PerformanceObserver")) {
            val p = JSObject(objectProto)
            for (n in listOf("observe", "unobserve", "disconnect")) method(p, n, 1) { _, _, _ -> Undefined }
            method(p, "takeRecords", 0) { _, _, _ -> newArray() }
            ctor(name, 1, p) { _, _, nt -> JSObject(protoFromCtor(nt ?: throw typeError("Constructor $name requires 'new'"), p)) }
        }
        method(g, "btoa", 1) { _, a, _ ->
            val s = str(a.arg(0)); if (s.any { it.code > 255 }) throw makeException(errorProto, "InvalidCharacterError: The string to be encoded contains characters outside of the Latin1 range.")
            Base64.getEncoder().encodeToString(s.toByteArray(Charsets.ISO_8859_1))
        }
        method(g, "atob", 1) { _, a, _ ->
            try { String(Base64.getMimeDecoder().decode(str(a.arg(0)).filter { !it.isWhitespace() }), Charsets.ISO_8859_1) } catch (e: IllegalArgumentException) { throw makeException(errorProto, "InvalidCharacterError: The string to be decoded is not correctly encoded.") }
        }
    }
}
