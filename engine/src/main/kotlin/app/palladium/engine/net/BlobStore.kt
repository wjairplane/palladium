package app.palladium.engine.net

/**
 * The objects behind `blob:` URLs (`URL.createObjectURL(blob)`): their bytes and type, kept until revoked, until the page that made them is
 * released ([dropOwner]) or until the total is over [MAX_BYTES] (the oldest go first). `HttpClient.fetch` answers `blob:` requests from here, so
 * scripts, workers, images and `fetch`/XHR all read them the same way. The URL is `blob:<origin>/<uuid>` as in a browser.
 */
class BlobStore {
    private class Entry(val bytes: ByteArray, val type: String, val owner: Any?)
    private val map = LinkedHashMap<String, Entry>()
    private var total = 0L

    @Synchronized fun create(bytes: ByteArray, type: String, origin: String, owner: Any?): String {
        val url = "blob:" + origin + "/" + java.util.UUID.randomUUID()
        map[url] = Entry(bytes, type, owner); total += bytes.size
        val it = map.entries.iterator()
        while (total > MAX_BYTES && it.hasNext()) { val e = it.next(); if (e.key == url) break; total -= e.value.bytes.size; it.remove() }
        return url
    }
    @Synchronized fun revoke(url: String) { map.remove(url.substringBefore('#'))?.let { total -= it.bytes.size } }
    @Synchronized fun dropOwner(owner: Any?) {
        val it = map.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (e.value.owner === owner) { total -= e.value.bytes.size; it.remove() } }
    }
    /** The response for a `blob:` request, or null if the URL was never made or has been revoked. */
    @Synchronized fun response(url: String): Response? {
        val e = map[url.substringBefore('#')] ?: return null
        return Response(url, 200, mapOf("content-type" to listOf(e.type), "content-length" to listOf(e.bytes.size.toString())), e.bytes)
    }
    @Synchronized fun size(): Int = map.size

    companion object {
        const val MAX_BYTES = 192L * 1024 * 1024
        /** The origin a `blob:` URL carries (`blob:https://a.example/uuid` -> `https://a.example`; `blob:null/uuid` -> `null`), or null if it isn't one. */
        fun originOf(url: String): String? {
            if (!url.startsWith("blob:", true)) return null
            val rest = url.substring(5)
            val slash = if (rest.startsWith("null/")) 4 else rest.indexOf('/', rest.indexOf("://").let { if (it < 0) 0 else it + 3 })
            return if (slash < 0) null else rest.substring(0, slash)
        }
    }
}
