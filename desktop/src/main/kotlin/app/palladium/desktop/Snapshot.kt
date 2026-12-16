package app.palladium.desktop

import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request
import app.palladium.engine.net.Response
import java.io.File
import java.security.MessageDigest

/**
 * SNAP=<dir>: the first run saves every response of the page under <dir> (by hash of the URL), later runs replay them without the network,
 * so two builds of the engine (or two widths) lay out exactly the same page. Without SNAP nothing changes.
 */
object Snapshot {
    /** SNAP_STRIP=cb,t: query parameters left out of the key (cache busters that change on every load). */
    private val strip = System.getenv("SNAP_STRIP")?.split(',')?.filter { it.isNotBlank() }.orEmpty()
    private fun key(u0: String): String {
        var u = u0
        for (p in strip) u = u.replace(Regex("([?&])" + Regex.escape(p) + "=[^&#]*(&|$)")) { m -> if (m.groupValues[2].isEmpty()) "" else m.groupValues[1] }
        u = u.replace(Regex("/rch/[^/]+/"), "/rch/_/").replace(Regex("/(ci|pat)/([^/]+)/\\d+/[^?#]*"), "/$1/$2/_")
        return rawKey(u)
    }
    private fun rawKey(u: String) = MessageDigest.getInstance("SHA-1").digest(u.toByteArray()).joinToString("") { "%02x".format(it) }
    private val postSeq = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private fun postKey(req: Request): String = if (req.method == "POST") req.url + "#post" + postSeq.computeIfAbsent(req.url) { java.util.concurrent.atomic.AtomicInteger() }.getAndIncrement() else req.url
    private val t0 = System.currentTimeMillis()
    fun install(http: HttpClient) {
        val dir = System.getenv("SNAP")?.let { File(it).also { d -> d.mkdirs() } } ?: return
        if (File(dir, "COMPLETE").exists()) http.replay = replay@{ req ->
            if (req.method == "OPTIONS") return@replay preflight(req)   // responses are keyed by URL, so a recorded preflight and its GET shared one entry: answer preflights alike
            if (System.getenv("SNAP_TIME_LOG") == "1") System.err.println("snaptime ${System.currentTimeMillis() - t0} ${req.method} ${req.url.take(100)}")
            var k = key(postKey(req)); var meta = File(dir, "$k.meta")
            // a request whose query changes on every load (a timestamp, a cache buster) is answered by the one recorded without its query, if any
            if (!meta.exists() && System.getenv("SNAP_IGNORE_QUERY") == "1") { val qless = key(req.url.substringBefore('?')); File(dir, "$qless.meta").takeIf { it.exists() }?.let { k = qless; meta = it } }
            if (!meta.exists()) { if (System.getenv("SNAP_MISS_LOG") == "1") System.err.println("snapshot miss: ${req.method} ${req.url}"); throw java.io.IOException("not in the snapshot: ${req.url}") }
            val lines = meta.readLines()
            val headers = lines.drop(2).filter { it.contains('\t') }.groupBy({ it.substringBefore('\t') }, { it.substringAfter('\t') })
            var body = File(dir, "$k.body").readBytes()
            // the Turnstile widget frame's URL holds an id api.js makes at random per load, and the frame page repeats it: put this load's id in the recorded page
            Regex("/rch/([^/]+)/").find(req.url)?.groupValues?.get(1)?.let { nid -> Regex("/rch/([^/]+)/").find(lines[0])?.groupValues?.get(1)?.let { oid -> if (oid != nid) body = String(body, Charsets.ISO_8859_1).replace(oid, nid).toByteArray(Charsets.ISO_8859_1) } }
            Response(lines[0], lines[1].toInt(), headers, body)
        } else {
            // saved under the URL asked for and the one answered (after redirects)
            val asked = ThreadLocal<String>()
            http.replay = { req -> asked.set(postKey(req)); null }
            http.rewrite = { r ->
                val head = listOf(r.url, r.status.toString()) + r.headers.filterKeys { it != null }.flatMap { (h, vs) -> vs.map { v -> h + "\t" + v.replace('\n', ' ') } }
                for (u in setOfNotNull(r.url, asked.get())) { val k = key(u); File(dir, "$k.meta").writeText(head.joinToString("\n")); File(dir, "$k.body").writeBytes(r.body) }
                r
            }
        }
    }
    /** A permissive answer to a CORS preflight: the origin, method and headers it asks for are allowed. */
    private fun preflight(req: Request): Response {
        val h = HashMap<String, List<String>>()
        h["Access-Control-Allow-Origin"] = listOf(req.headers["Origin"] ?: "*")
        h["Access-Control-Allow-Methods"] = listOf("GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS")
        req.headers["Access-Control-Request-Headers"]?.let { h["Access-Control-Allow-Headers"] = listOf(it) }
        h["Access-Control-Allow-Credentials"] = listOf("true")
        return Response(req.url, 204, h, ByteArray(0))
    }
    /** SOAK_SNAPS=dir1:dir2:...: replays the recorded responses of several sites in one HttpClient (responses are keyed by URL, so sites don't collide). */
    fun installMulti(http: HttpClient, dirs: List<File>) {
        val ok = dirs.filter { File(it, "COMPLETE").exists() }
        http.replay = { req ->
            val k = key(req.url)
            val d = ok.firstOrNull { File(it, "$k.meta").exists() } ?: run { if (System.getenv("SNAP_MISS_LOG") == "1") System.err.println("snapshot miss: ${req.method} ${req.url}"); throw java.io.IOException("not in the snapshot: ${req.url}") }
            val lines = File(d, "$k.meta").readLines()
            val headers = lines.drop(2).filter { it.contains('\t') }.groupBy({ it.substringBefore('\t') }, { it.substringAfter('\t') })
            Response(lines[0], lines[1].toInt(), headers, File(d, "$k.body").readBytes())
        }
    }
    /** Marks the snapshot complete (call after the page has loaded): the next run replays it. */
    fun finish() { System.getenv("SNAP")?.let { d -> if (!File(d, "COMPLETE").exists()) File(d, "COMPLETE").writeText("1") } }
}
