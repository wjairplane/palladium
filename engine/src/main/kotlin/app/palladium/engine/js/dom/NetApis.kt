package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.js.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request
import java.net.URI

/**
 * Networking for page scripts. Kotlin supplies a few primitives (`__net.fetch/encode/decode`, `document.cookie`,
 * `document.referrer`, `EventTarget`); `net-prelude.js` builds fetch, XMLHttpRequest, Headers, Request, Response,
 * Blob, FormData, AbortController and TextEncoder/Decoder on top of them.
 * Requests are performed synchronously when called (the JS thread blocks), with CORS enforced for cross-origin requests.
 */
object NetApis {
    private val STATUS = mapOf(200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content", 301 to "Moved Permanently", 302 to "Found", 303 to "See Other",
        304 to "Not Modified", 307 to "Temporary Redirect", 308 to "Permanent Redirect", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
        409 to "Conflict", 410 to "Gone", 429 to "Too Many Requests", 500 to "Internal Server Error", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout")
    private val FORBIDDEN = setOf("cookie", "cookie2", "host", "origin", "referer", "user-agent", "content-length", "connection", "accept-encoding", "transfer-encoding", "upgrade", "via", "dnt", "te", "trailer", "keep-alive")
    private val SAFE_HEADERS = setOf("accept", "accept-language", "content-language", "content-type")
    private val SAFE_RESPONSE = setOf("cache-control", "content-language", "content-length", "content-type", "expires", "last-modified", "pragma")
    private val SIMPLE_TYPES = setOf("application/x-www-form-urlencoded", "multipart/form-data", "text/plain")

    private fun origin(u: String): String = try { URI(u).let { if (it.host != null) "${it.scheme}://${it.rawAuthority.substringAfter('@')}" else "null" } } catch (e: Exception) { "null" }

    fun install(r: Realm, doc: Document, host: DomBindings.Host, http: HttpClient, referrer: String) = with(r) {
        fun str(v: Any?) = JS.toStringSafe(v)
        val docUrl = doc.url
        val docOrigin = origin(docUrl)
        val ref = docUrl.substringBefore('#')

        // ---- EventTarget constructor (reuses the hub's listener machinery)
        val etProto = JSObject(objectProto)
        ctor("EventTarget", 0, etProto) { _, _, nt -> JSObject(protoFromCtor(nt ?: throw typeError("Constructor EventTarget requires 'new'"), etProto)) }
        host.hub.installTargetMethods(etProto)

        // ---- document.cookie / referrer
        (host.wrap(doc) as JSObject).proto?.let { dp ->
            accessor(dp, "cookie", { _, _, _ -> http.cookies.header(docUrl, fromScript = true) ?: "" }) { _, a, _ -> http.cookies.set(docUrl, str(a.arg(0)), fromScript = true); Undefined }
            getter(dp, "referrer") { _, _, _ -> referrer }
        }

        // ---- __net primitives
        val net = JSObject(objectProto)
        method(net, "encode", 1) { _, a, _ -> TypedArrays.newUint8Array(r, str(a.arg(0)).toByteArray(Charsets.UTF_8)) }
        method(net, "decode", 1) { _, a, _ ->
            val b = TypedArrays.bytesOf(a.arg(0)) ?: ByteArray(0)
            val off = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) 3 else 0
            String(b, off, b.size - off, Charsets.UTF_8)
        }
        method(net, "fetch", 5) { _, a, _ ->
            val method = str(a.arg(0)).uppercase(); val abs = str(a.arg(1)); val creds = str(a.arg(4))
            val scheme = abs.substringBefore(':').lowercase()
            if (scheme != "http" && scheme != "https" && scheme != "data") throw typeError("Failed to fetch: unsupported URL scheme '$scheme'")
            val cross = scheme != "data" && origin(abs) != docOrigin
            val headers = LinkedHashMap<String, String>()
            (a.arg(2) as? JSArray)?.let { arr ->
                for (i in 0 until arr.length.toInt()) { val p = arr.getIndex(i) as? JSObject ?: continue; val k = str(p.get("0", p)); if (k.lowercase() !in FORBIDDEN) headers[k] = str(p.get("1", p)) }
            }
            if (headers.keys.none { it.equals("accept", true) }) headers["Accept"] = "*/*"
            val body = if (method == "GET" || method == "HEAD") null else TypedArrays.bytesOf(a.arg(3))
            val withCreds = when (creds) { "omit" -> false; "include" -> true; else -> !cross }
            if (cross || (method != "GET" && method != "HEAD")) headers["Origin"] = docOrigin
            try {
                if (cross) {
                    val unsafeHeaders = headers.keys.filter { it.lowercase() !in SAFE_HEADERS && !it.equals("origin", true) }.map { it.lowercase() }
                    val ct = headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value?.substringBefore(';')?.trim()?.lowercase()
                    if (method !in setOf("GET", "HEAD", "POST") || unsafeHeaders.isNotEmpty() || (ct != null && ct !in SIMPLE_TYPES)) {
                        val ph = HashMap<String, String>(); ph["Origin"] = docOrigin; ph["Access-Control-Request-Method"] = method
                        val asked = unsafeHeaders + (if (ct != null && ct !in SIMPLE_TYPES) listOf("content-type") else emptyList())
                        if (asked.isNotEmpty()) ph["Access-Control-Request-Headers"] = asked.sorted().joinToString(",")
                        val pre = http.fetch(Request(abs, "OPTIONS", ph, null, ref, credentials = withCreds))
                        val allowOrigin = pre.header("access-control-allow-origin")
                        val okOrigin = (allowOrigin == "*" && !withCreds) || allowOrigin == docOrigin
                        val methods = (pre.header("access-control-allow-methods") ?: "").split(',').map { it.trim().uppercase() }
                        val hdrs = (pre.header("access-control-allow-headers") ?: "").split(',').map { it.trim().lowercase() }
                        if (!pre.ok || !okOrigin || (method !in setOf("GET", "HEAD", "POST") && method !in methods && "*" !in methods) || asked.any { it !in hdrs && "*" !in hdrs })
                            throw typeError("Failed to fetch: CORS preflight failed for $abs")
                    }
                }
                val resp = http.fetch(Request(abs, method, headers, body, ref, credentials = withCreds))
                var exposed = emptySet<String>()
                if (cross) {
                    val acao = resp.header("access-control-allow-origin")
                    val ok = (acao == "*" && !withCreds) || (acao == docOrigin && (!withCreds || resp.header("access-control-allow-credentials") == "true"))
                    if (!ok) throw typeError("Failed to fetch: blocked by CORS policy ($abs)")
                    exposed = (resp.header("access-control-expose-headers") ?: "").split(',').map { it.trim().lowercase() }.toSet()
                }
                val out = JSObject(objectProto)
                out.defineData("status", resp.status.toDouble(), PWEC)
                out.defineData("statusText", STATUS[resp.status] ?: "", PWEC)
                out.defineData("url", resp.url, PWEC)
                out.defineData("cors", cross, PWEC)
                val pairs = ArrayList<Any?>()
                for ((k, vs) in resp.headers) if (k != null && k.lowercase() != "set-cookie" && k.lowercase() != "set-cookie2" && (!cross || k.lowercase() in SAFE_RESPONSE || k.lowercase() in exposed || "*" in exposed))
                    pairs.add(newArray(listOf(k.lowercase(), vs.joinToString(", "))))
                out.defineData("headers", newArray(pairs), PWEC)
                out.defineData("body", TypedArrays.newUint8Array(r, resp.body), PWEC)
                out
            } catch (e: java.io.IOException) { throw typeError("Failed to fetch: ${e.message ?: e.javaClass.simpleName}") }
        }
        global.defineData("__net", net, PWC)

        val src = NetApis::class.java.getResourceAsStream("/app/palladium/net-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }
        if (src != null) try { evalScript(src, "net-prelude.js") } catch (e: JSException) { reportError(e.value) }
    }
}
