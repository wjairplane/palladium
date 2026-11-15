package app.palladium.desktop

import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import java.io.File
import java.security.MessageDigest

/**
 * SNAP=<dir>: the first run saves every response of the page under <dir> (by hash of the URL), later runs replay them without the network,
 * so two builds of the engine (or two widths) lay out exactly the same page. Without SNAP nothing changes.
 */
object Snapshot {
    private fun key(u: String) = MessageDigest.getInstance("SHA-1").digest(u.toByteArray()).joinToString("") { "%02x".format(it) }
    fun install(http: HttpClient) {
        val dir = System.getenv("SNAP")?.let { File(it).also { d -> d.mkdirs() } } ?: return
        if (File(dir, "COMPLETE").exists()) http.replay = { req ->
            var k = key(req.url); var meta = File(dir, "$k.meta")
            // a request whose query changes on every load (a timestamp, a cache buster) is answered by the one recorded without its query, if any
            if (!meta.exists() && System.getenv("SNAP_IGNORE_QUERY") == "1") { val qless = key(req.url.substringBefore('?')); File(dir, "$qless.meta").takeIf { it.exists() }?.let { k = qless; meta = it } }
            if (!meta.exists()) { if (System.getenv("SNAP_MISS_LOG") == "1") System.err.println("snapshot miss: ${req.method} ${req.url}"); throw java.io.IOException("not in the snapshot: ${req.url}") }
            val lines = meta.readLines()
            val headers = lines.drop(2).filter { it.contains('\t') }.groupBy({ it.substringBefore('\t') }, { it.substringAfter('\t') })
            Response(lines[0], lines[1].toInt(), headers, File(dir, "$k.body").readBytes())
        } else {
            // saved under the URL asked for and the one answered (after redirects)
            val asked = ThreadLocal<String>()
            http.replay = { req -> asked.set(req.url); null }
            http.rewrite = { r ->
                val head = listOf(r.url, r.status.toString()) + r.headers.filterKeys { it != null }.flatMap { (h, vs) -> vs.map { v -> h + "\t" + v.replace('\n', ' ') } }
                for (u in setOfNotNull(r.url, asked.get())) { val k = key(u); File(dir, "$k.meta").writeText(head.joinToString("\n")); File(dir, "$k.body").writeBytes(r.body) }
                r
            }
        }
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
