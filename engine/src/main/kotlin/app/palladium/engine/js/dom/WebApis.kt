package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.js.*
import app.palladium.engine.layout.UrlUtil
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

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

/** Window-level Web APIs that need no page access: URL, URLSearchParams, Image, storage, media queries, observers, base64, performance. */
object WebApis {
    private val local = java.util.concurrent.ConcurrentHashMap<String, LinkedHashMap<String, String>>()

    fun install(r: Realm, doc: Document, host: DomBindings.Host, viewportW: Double, viewportH: Double) = with(r) {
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
        fun iter(name: String, f: (Pair<String, String>) -> Any?) = method(spProto, name, 0) { t, _, _ -> val arr = newArray(sp(t).list.map(f)); call(arr.get(symIterator, arr), arr, emptyArray()) }
        iter("keys") { it.first }; iter("values") { it.second }; iter("entries") { newArray(listOf(it.first, it.second)) }
        spProto.defineData(symIterator, spProto.get("entries", spProto), PWC)
        getter(spProto, "size") { t, _, _ -> sp(t).list.size.toDouble() }

        // ---- URL
        val urlProto = JSObject(objectProto)
        fun u(t: Any?) = t as? UrlObj ?: throw typeError("Illegal invocation")
        fun parseUrl(s: String, base: Any?): String {
            val abs = if (base !== Undefined && base !== JSNull) UrlUtil.resolve(str(base), s) else s
            val uri = try { URI(abs.trim()) } catch (e: Exception) { throw typeError("Failed to construct 'URL': Invalid URL") }
            if (uri.scheme == null || (uri.host == null && uri.scheme in setOf("http", "https"))) throw typeError("Failed to construct 'URL': Invalid URL")
            return uri.toString()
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
        fun storage(name: String, store: MutableMap<String, String>): JSObject {
            val o = JSObject(objectProto)
            method(o, "getItem", 1) { _, a, _ -> store[str(a.arg(0))] ?: JSNull }
            method(o, "setItem", 2) { _, a, _ -> store[str(a.arg(0))] = str(a.arg(1)); Undefined }
            method(o, "removeItem", 1) { _, a, _ -> store.remove(str(a.arg(0))); Undefined }
            method(o, "clear", 0) { _, _, _ -> store.clear(); Undefined }
            method(o, "key", 1) { _, a, _ -> store.keys.toList().getOrNull(JS.toNumber(a.arg(0)).toInt()) ?: JSNull }
            getter(o, "length") { _, _, _ -> store.size.toDouble() }
            return o
        }
        val origin = try { URI(doc.url).let { if (it.host != null) "${it.scheme}://${it.rawAuthority}" else doc.url } } catch (e: Exception) { doc.url }
        g.defineData("localStorage", storage("localStorage", synchronized(local) { local.getOrPut(origin) { LinkedHashMap() } }), PWC)
        g.defineData("sessionStorage", storage("sessionStorage", LinkedHashMap()), PWC)

        // ---- viewport, media queries, performance, observers, base64
        g.defineData("innerWidth", viewportW, PWEC); g.defineData("innerHeight", viewportH, PWEC)
        g.defineData("outerWidth", viewportW, PWEC); g.defineData("outerHeight", viewportH, PWEC)
        g.defineData("devicePixelRatio", 1.0, PWEC)
        g.defineData("scrollX", 0.0, PWEC); g.defineData("scrollY", 0.0, PWEC); g.defineData("pageXOffset", 0.0, PWEC); g.defineData("pageYOffset", 0.0, PWEC)
        for (n in listOf("scrollTo", "scrollBy", "scroll", "focus", "blur", "alert", "print")) method(g, n, 0) { _, _, _ -> Undefined }
        method(g, "matchMedia", 1) { _, a, _ ->
            val m = JSObject(objectProto); val q = str(a.arg(0))
            m.defineData("media", q, PWEC); m.defineData("matches", false, PWEC)
            for (n in listOf("addListener", "removeListener", "addEventListener", "removeEventListener")) method(m, n, 1) { _, _, _ -> Undefined }
            m
        }
        val t0 = System.nanoTime()
        val perf = JSObject(objectProto)
        method(perf, "now", 0) { _, _, _ -> (System.nanoTime() - t0) / 1e6 }
        perf.defineData("timeOrigin", System.currentTimeMillis().toDouble(), PWEC)
        for (n in listOf("mark", "measure", "clearMarks", "clearMeasures")) method(perf, n, 1) { _, _, _ -> Undefined }
        g.defineData("performance", perf, PWC)
        for (name in listOf("MutationObserver", "IntersectionObserver", "ResizeObserver", "PerformanceObserver")) {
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
