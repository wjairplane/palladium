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
 * On a live page fetch and async XHR go to the network on the page's pool and their results come back as tasks; elsewhere (and
 * synchronous XHR) the script thread waits. CORS is enforced for cross-origin requests.
 */
object NetApis {
    private val STATUS = mapOf(200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content", 301 to "Moved Permanently", 302 to "Found", 303 to "See Other",
        304 to "Not Modified", 307 to "Temporary Redirect", 308 to "Permanent Redirect", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
        409 to "Conflict", 410 to "Gone", 429 to "Too Many Requests", 500 to "Internal Server Error", 502 to "Bad Gateway", 503 to "Service Unavailable", 504 to "Gateway Timeout")
    private val FORBIDDEN = setOf("cookie", "cookie2", "host", "origin", "referer", "user-agent", "content-length", "connection", "accept-encoding", "transfer-encoding", "upgrade", "via", "dnt", "te", "trailer", "keep-alive")
    private val SAFE_HEADERS = setOf("accept", "accept-language", "content-language", "content-type")
    private val SAFE_RESPONSE = setOf("cache-control", "content-language", "content-length", "content-type", "expires", "last-modified", "pragma")
    private val SIMPLE_TYPES = setOf("application/x-www-form-urlencoded", "multipart/form-data", "text/plain")

    /** The playability status and reason of a YouTube player response, and which kinds of stream it names (the body itself is never logged). */
    internal fun playerSummary(body: ByteArray): String {
        val t = String(body, 0, minOf(body.size, 400_000), Charsets.UTF_8)
        val m = Regex("\"playabilityStatus\"\\s*:\\s*\\{\\s*\"status\"\\s*:\\s*\"([A-Z_]+)\"").find(t)
        val reason = Regex("\"reason\"\\s*:\\s*\"([^\"]{0,120})\"").find(t.substring(m?.range?.last ?: 0))?.groupValues?.get(1)
        return "playabilityStatus=${m?.groupValues?.get(1) ?: "none"}" + (if (m?.groupValues?.get(1) != "OK" && reason != null) " reason='$reason'" else "") +
            ", streamingData=${"\"streamingData\"" in t}, adaptiveFormats=${"\"adaptiveFormats\"" in t}, serverAbrStreamingUrl=${"serverAbrStreamingUrl" in t}, ${body.size} bytes"
    }

    private fun origin(u: String): String = try { URI(u).let { if (it.host != null) "${it.scheme}://${it.rawAuthority.substringAfter('@')}" else "null" } } catch (e: Exception) { "null" }

    /**
     * [background] runs a task off the script thread (false if it can't: the page is closing) and [post] brings one back to it as
     * a task; given both (a live page), fetch and async XHR don't block the script thread.
     */
    fun install(r: Realm, doc: Document, host: DomBindings.Host, http: HttpClient, referrer: String, referrerPolicy: () -> String = { "" }, background: ((() -> Unit) -> Boolean)? = null, post: (((() -> Unit)) -> Unit)? = null, blobOwner: Any? = null) = with(r) {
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
        method(net, "digest", 2) { _, a, _ ->
            val alg = str(a.arg(0)).takeIf { it in setOf("SHA-1", "SHA-256", "SHA-384", "SHA-512") } ?: throw typeError("Unrecognized algorithm name")
            TypedArrays.newUint8Array(r, java.security.MessageDigest.getInstance(alg).digest(TypedArrays.bytesOf(a.arg(1)) ?: ByteArray(0)))
        }
        // blob: URLs (URL.createObjectURL); a worker's `base` is its creator's document URL for relative URLs
        method(net, "blobUrl", 2) { _, a, _ -> http.blobs.create(TypedArrays.bytesOf(a.arg(0)) ?: ByteArray(0), str(a.arg(1)), docOrigin, blobOwner) }
        method(net, "blobRevoke", 1) { _, a, _ -> http.blobs.revoke(str(a.arg(0))); Undefined }
        method(net, "base", 0) { _, _, _ -> docUrl }
        /** A request as the script made it, checked and ready to go to the network (built on the script thread). */
        class Prepared(val method: String, val abs: String, val cross: Boolean, val headers: Map<String, String>, val body: ByteArray?, val withCreds: Boolean, val noCors: Boolean = false, val blob: app.palladium.engine.net.Response? = null)
        class Result(val status: Int, val url: String, val cross: Boolean, val headers: List<Pair<String, String>>, val body: ByteArray, val opaque: Boolean = false)
        class FetchError(msg: String) : Exception(msg)
        fun prepare(a: Array<Any?>): Prepared {
            val method = str(a.arg(0)).uppercase(); val abs = str(a.arg(1)); val creds = str(a.arg(4))
            val scheme = abs.substringBefore(':').lowercase()
            if (scheme != "http" && scheme != "https" && scheme != "data" && scheme != "blob") throw typeError("Failed to fetch: unsupported URL scheme '$scheme'")
            val cross = scheme != "data" && scheme != "blob" && origin(abs) != docOrigin
            val headers = LinkedHashMap<String, String>()
            (a.arg(2) as? JSArray)?.let { arr ->
                for (i in 0 until arr.length.toInt()) { val p = arr.getIndex(i) as? JSObject ?: continue; val k = str(p.get("0", p)); if (k.lowercase() !in FORBIDDEN && !k.lowercase().startsWith("sec-") && !k.lowercase().startsWith("proxy-")) headers[k] = str(p.get("1", p)) }
            }
            if (headers.keys.none { it.equals("accept", true) }) headers["Accept"] = "*/*"
            val body = if (method == "GET" || method == "HEAD") null else TypedArrays.bytesOf(a.arg(3))
            val withCreds = when (creds) { "omit" -> false; "include" -> true; else -> !cross }
            if (cross || (method != "GET" && method != "HEAD")) headers["Origin"] = docOrigin
            // a blob: URL is resolved when fetch()/send() is called, not when the request's turn on the pool comes: revoking it right after is fine
            val blob = if (scheme == "blob") http.blobs.response(abs) else null
            return Prepared(method, abs, cross, headers, body, withCreds, noCors = cross && a.size > 6 && str(a.arg(6)) == "no-cors", blob = blob)
        }
        /** The network part, CORS checks included; no JS values, so it can run on another thread. */
        fun perform(q: Prepared): Result {
            try {
                if (q.cross && !q.noCors) {
                    val unsafeHeaders = q.headers.keys.filter { it.lowercase() !in SAFE_HEADERS && !it.equals("origin", true) }.map { it.lowercase() }
                    val ct = q.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value?.substringBefore(';')?.trim()?.lowercase()
                    if (q.method !in setOf("GET", "HEAD", "POST") || unsafeHeaders.isNotEmpty() || (ct != null && ct !in SIMPLE_TYPES)) {
                        val ph = HashMap<String, String>(); ph["Origin"] = docOrigin; ph["Access-Control-Request-Method"] = q.method
                        val asked = unsafeHeaders + (if (ct != null && ct !in SIMPLE_TYPES) listOf("content-type") else emptyList())
                        if (asked.isNotEmpty()) ph["Access-Control-Request-Headers"] = asked.sorted().joinToString(",")
                        val pre = http.fetch(Request(q.abs, "OPTIONS", ph, null, ref, credentials = false, referrerPolicy = referrerPolicy()))
                        val allowOrigin = pre.header("access-control-allow-origin")
                        val okOrigin = (allowOrigin == "*" && !q.withCreds) || allowOrigin == docOrigin
                        val methods = (pre.header("access-control-allow-methods") ?: "").split(',').map { it.trim().uppercase() }
                        val hdrs = (pre.header("access-control-allow-headers") ?: "").split(',').map { it.trim().lowercase() }
                        if (!pre.ok || !okOrigin || (q.method !in setOf("GET", "HEAD", "POST") && q.method !in methods && "*" !in methods) || asked.any { it !in hdrs && "*" !in hdrs })
                            throw FetchError("Failed to fetch: CORS preflight failed for ${q.abs}")
                    }
                }
                val resp = q.blob ?: http.fetch(Request(q.abs, q.method, q.headers, q.body, ref, credentials = q.withCreds, mode = if (q.noCors) "no-cors" else "cors", referrerPolicy = referrerPolicy()))
                // mode 'no-cors' (beacons: `fetch(url, { mode: 'no-cors' })`): the request goes out, the page gets an opaque response (status 0, nothing readable)
                if (q.noCors) return Result(0, "", true, emptyList(), ByteArray(0), opaque = true)
                var exposed = emptySet<String>()
                if (q.cross) {
                    val acao = resp.header("access-control-allow-origin")
                    val ok = (acao == "*" && !q.withCreds) || (acao == docOrigin && (!q.withCreds || resp.header("access-control-allow-credentials") == "true"))
                    if (!ok) throw FetchError("Failed to fetch: blocked by CORS policy (${q.abs})")
                    exposed = (resp.header("access-control-expose-headers") ?: "").split(',').map { it.trim().lowercase() }.toSet()
                }
                val pairs = ArrayList<Pair<String, String>>()
                for ((k, vs) in resp.headers) if (k != null && k.lowercase() != "set-cookie" && k.lowercase() != "set-cookie2" && (!q.cross || k.lowercase() in SAFE_RESPONSE || k.lowercase() in exposed || "*" in exposed))
                    pairs.add(k.lowercase() to vs.joinToString(", "))
                // diagnostics: what a YouTube/Google API said when it refused a request (its own error text names the invalid field) and what we sent
                if (resp.status >= 400 && q.abs.contains("/youtubei/")) host.log("youtube HTTP ${resp.status} for ${q.method} ${q.abs.substringBefore('?').substringAfter("youtube.com")}: request body ${q.body?.size ?: 0} bytes (${q.headers.entries.firstOrNull { it.key.equals("content-encoding", true) }?.value ?: "plain"}), answer: " +
                    String(resp.body, 0, minOf(resp.body.size, 600), Charsets.UTF_8).replace(Regex("\\s+"), " "))
                if (q.abs.contains("/youtubei/v1/player")) host.log("youtube player response: HTTP ${resp.status}, ${playerSummary(resp.body)}")
                return Result(resp.status, resp.url, q.cross, pairs, resp.body)
            } catch (e: java.io.IOException) { throw FetchError("Failed to fetch: ${e.message ?: e.javaClass.simpleName}") }
        }
        fun toJs(res: Result): JSObject {
            val out = JSObject(objectProto)
            out.defineData("status", res.status.toDouble(), PWEC)
            out.defineData("statusText", STATUS[res.status] ?: "", PWEC)
            out.defineData("url", res.url, PWEC)
            out.defineData("cors", res.cross, PWEC); out.defineData("opaque", res.opaque, PWEC)
            out.defineData("headers", newArray(res.headers.map { newArray(listOf(it.first, it.second)) }), PWEC)
            out.defineData("body", TypedArrays.newUint8Array(r, res.body), PWEC)
            return out
        }
        // the data a blob: URL names right now, shaped like a fetch result (XMLHttpRequest.send takes it before its deferred run), or null
        method(net, "blobRead", 1) { _, a, _ ->
            val resp = http.blobs.response(str(a.arg(0))) ?: return@method JSNull
            toJs(Result(resp.status, resp.url, false, resp.headers.filterKeys { it != null }.map { it.key.lowercase() to it.value.joinToString(", ") }, resp.body))
        }
        method(net, "fetch", 5) { _, a, _ -> try { toJs(perform(prepare(a))) } catch (e: FetchError) { throw typeError(e.message ?: "Failed to fetch") } }
        // fetch and async XMLHttpRequest on a live page: the network runs on the page's pool and the result comes back as a task,
        // so the script thread keeps running timers and events meanwhile. Without [background] (a deterministic page) it is synchronous.
        method(net, "fetchAsync", 7) { _, a, _ ->
            val cb = a.arg(5)
            val q = prepare(a)
            val bg = background; val ps = post
            if (bg == null || ps == null) {
                val (res, err) = try { toJs(perform(q)) to null } catch (e: FetchError) { null to e.message }
                r.call(cb, Undefined, arrayOf(err ?: JSNull, res ?: Undefined))
            } else if (!bg({ val out = try { perform(q) } catch (e: FetchError) { e } catch (e: Exception) { FetchError("Failed to fetch: $e") }
                    ps { r.call(cb, Undefined, if (out is Result) arrayOf(JSNull, toJs(out)) else arrayOf((out as Exception).message ?: "Failed to fetch", Undefined)) } }))
                throw typeError("Failed to fetch: the page is closing")
            Undefined
        }
        // new FormData(form): the form's entries as a browser builds them (the submit button is not among them)
        method(net, "formEntries", 1) { _, a, _ ->
            val f = (a.arg(0) as? NodeObj)?.node as? app.palladium.engine.dom.Element
            if (f == null || !f.isHtml("form")) throw typeError("Failed to construct 'FormData': parameter 1 is not of type 'HTMLFormElement'.")
            newArray(app.palladium.engine.browser.Forms.dataSet(f, null).map { newArray(listOf(it.first, it.second)) })
        }
        global.defineData("__net", net, PWC)

        NetApis::class.java.getResourceAsStream("/app/palladium/streams-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "streams-prelude.js") } }
        val src = NetApis::class.java.getResourceAsStream("/app/palladium/net-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }
        if (src != null) isolate { evalScript(src, "net-prelude.js"); host.hub.registerMessageEvent() }
        NetApis::class.java.getResourceAsStream("/app/palladium/range-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "range-prelude.js") } }
        NetApis::class.java.getResourceAsStream("/app/palladium/platform-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "platform-prelude.js") } }
        NetApis::class.java.getResourceAsStream("/app/palladium/webrtc-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "webrtc-prelude.js") } }
        NetApis::class.java.getResourceAsStream("/app/palladium/canvas-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "canvas-prelude.js") } }
    }
}
