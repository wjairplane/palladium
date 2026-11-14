package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.js.*
import app.palladium.engine.layout.UrlUtil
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
    fun serialize() = list.joinToString("&") { enc(it.first) + "=" + enc(it.second) }
    fun parse(q: String) { list.clear(); q.removePrefix("?").split('&').filter { it.isNotEmpty() }.forEach { p -> list.add(dec(p.substringBefore('=')) to dec(p.substringAfter('=', ""))) } }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }
}

private class UrlObj(proto: JSObject?, var href: String) : JSObject(proto) {
    var params: ParamsObj? = null
    override val className get() = "URL"
    val uri: URI get() = URI(href)
}

/** A Storage object: its keys are the area's keys, except that what the prototype has (getItem, length, ...) wins, as on the web. */
private class StorageObj(proto: JSObject?, val area: StorageArea, val quota: (String) -> JSException) : JSObject(proto) {
    init { toDict() }   // own-property lookups are overridden: never shape-cached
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
                init is JSArray -> for (i in 0 until init.length.toInt()) { val pair = init.getIndex(i) as? JSObject ?: continue; p.list.add(str(pair.get("0", pair)) to str(pair.get("1", pair))) }
                init is JSObject -> for (k in init.ownKeys()) if (k is String && init.getOwnProperty(k)?.enumerable == true) p.list.add(k to str(init.get(k, init)))
                else -> p.parse(str(init))
            }
        }
        ctor("URLSearchParams", 0, spProto) { _, a, nt ->
            val p = ParamsObj(protoFromCtor(nt ?: throw typeError("Constructor URLSearchParams requires 'new'"), spProto)); fill(p, a.arg(0)); p
        }
        fun changed(p: ParamsObj) = p.onChange?.invoke()
        method(spProto, "append", 2) { t, a, _ -> sp(t).list.add(str(a.arg(0)) to str(a.arg(1))); changed(sp(t)); Undefined }
        method(spProto, "delete", 1) { t, a, _ -> sp(t).list.removeAll { it.first == str(a.arg(0)) }; changed(sp(t)); Undefined }
        method(spProto, "get", 1) { t, a, _ -> sp(t).list.firstOrNull { it.first == str(a.arg(0)) }?.second ?: JSNull }
        method(spProto, "getAll", 1) { t, a, _ -> newArray(sp(t).list.filter { it.first == str(a.arg(0)) }.map { it.second }) }
        method(spProto, "has", 1) { t, a, _ -> sp(t).list.any { it.first == str(a.arg(0)) } }
        method(spProto, "set", 2) { t, a, _ ->
            val p = sp(t); val k = str(a.arg(0)); val i = p.list.indexOfFirst { it.first == k }
            if (i < 0) p.list.add(k to str(a.arg(1))) else { p.list[i] = k to str(a.arg(1)); var j = p.list.size - 1; while (j > i) { if (p.list[j].first == k) p.list.removeAt(j); j-- } }
            changed(p); Undefined
        }
        method(spProto, "sort", 0) { t, _, _ -> sp(t).list.sortBy { it.first }; changed(sp(t)); Undefined }
        method(spProto, "toString", 0) { t, _, _ -> sp(t).serialize() }
        method(spProto, "forEach", 1) { t, a, _ -> val f = fnArg(a.arg(0), "forEach"); sp(t).list.toList().forEach { call(f, a.arg(1), arrayOf(it.second, it.first, t)) }; Undefined }
        fun iter(name: String, f: (Pair<String, String>) -> Any?) = method(spProto, name, 0) { t, _, _ -> val arr = newArray(sp(t).list.map(f)); call(arr.get(symIterator, arr), arr, NO_ARGS) }
        iter("keys") { it.first }; iter("values") { it.second }; iter("entries") { newArray(listOf(it.first, it.second)) }
        spProto.defineData(symIterator, spProto.get("entries", spProto), PWC)
        getter(spProto, "size") { t, _, _ -> sp(t).list.size.toDouble() }

        // ---- URL
        val urlProto = JSObject(objectProto)
        fun u(t: Any?) = t as? UrlObj ?: throw typeError("Illegal invocation")
        fun parseUrl(s: String, base: Any?): String {
            val abs = if (base !== Undefined && base !== JSNull) UrlUtil.resolve(str(base), s) else s
            val uri = try { URI(UrlUtil.encode(abs.trim())) } catch (e: Exception) { throw typeError("Failed to construct 'URL': Invalid URL") }
            if (uri.scheme == null || (uri.host == null && uri.scheme in setOf("http", "https"))) throw typeError("Failed to construct 'URL': Invalid URL")
            return UrlUtil.dotSegments(uri)
        }
        ctor("URL", 1, urlProto) { _, a, nt ->
            UrlObj(protoFromCtor(nt ?: throw typeError("Constructor URL requires 'new'"), urlProto), parseUrl(str(a.arg(0)), a.arg(1)))
        }
        fun rebuild(o: UrlObj, path: String? = null, query: String? = null, frag: String? = null) {
            val x = o.uri
            o.href = buildString {
                append(x.scheme).append(':')
                if (x.rawAuthority != null) append("//").append(x.rawAuthority)
                append(path ?: x.rawPath ?: "")
                (query ?: x.rawQuery)?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
                (frag ?: x.rawFragment)?.takeIf { it.isNotEmpty() }?.let { append('#').append(it) }
            }
            o.params?.parse(o.uri.rawQuery ?: "")
        }
        accessor(urlProto, "href", { t, _, _ -> u(t).href }) { t, a, _ -> u(t).href = parseUrl(str(a.arg(0)), Undefined); u(t).params?.parse(u(t).uri.rawQuery ?: ""); Undefined }
        getter(urlProto, "protocol") { t, _, _ -> u(t).uri.scheme + ":" }
        getter(urlProto, "host") { t, _, _ -> u(t).uri.rawAuthority?.substringAfter('@') ?: "" }
        getter(urlProto, "hostname") { t, _, _ -> u(t).uri.host ?: "" }
        getter(urlProto, "port") { t, _, _ -> u(t).uri.port.let { if (it < 0) "" else it.toString() } }
        getter(urlProto, "origin") { t, _, _ -> u(t).uri.let { if (it.host != null) "${it.scheme}://${it.rawAuthority?.substringAfter('@')}" else "null" } }
        getter(urlProto, "username") { t, _, _ -> u(t).uri.userInfo?.substringBefore(':') ?: "" }
        getter(urlProto, "password") { t, _, _ -> u(t).uri.userInfo?.substringAfter(':', "") ?: "" }
        accessor(urlProto, "pathname", { t, _, _ -> u(t).uri.rawPath.let { if (it.isNullOrEmpty() && u(t).uri.host != null) "/" else it ?: "" } }) { t, a, _ -> rebuild(u(t), path = str(a.arg(0)).let { if (it.startsWith("/")) it else "/$it" }); Undefined }
        accessor(urlProto, "search", { t, _, _ -> u(t).uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: "" }) { t, a, _ -> rebuild(u(t), query = str(a.arg(0)).removePrefix("?")); Undefined }
        accessor(urlProto, "hash", { t, _, _ -> u(t).uri.rawFragment?.takeIf { it.isNotEmpty() }?.let { "#$it" } ?: "" }) { t, a, _ -> rebuild(u(t), frag = str(a.arg(0)).removePrefix("#")); Undefined }
        getter(urlProto, "searchParams") { t, _, _ ->
            val o = u(t)
            o.params ?: ParamsObj(spProto).also { p -> p.parse(o.uri.rawQuery ?: ""); p.onChange = { rebuild(o, query = p.serialize()); p.parse(p.serialize()) }; o.params = p }
        }
        method(urlProto, "toString", 0) { t, _, _ -> u(t).href }
        method(urlProto, "toJSON", 0) { t, _, _ -> u(t).href }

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
