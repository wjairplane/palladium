package app.palladium.engine.net

import java.io.*
import java.util.concurrent.Executors

/**
 * HTTP cache for subresources (images, stylesheets, scripts, fonts) following Cache-Control/Expires and validating with
 * ETag/Last-Modified: a fresh copy is used without asking the network, a stale one with a validator is revalidated (a 304 costs one
 * round trip and no body). In memory (LRU, [memBytes]) and, once [dir] is set, on disk (LRU by file time, [diskBytes]), so it
 * survives restarts. Never stored: `no-store`, responses that vary on anything but the request's constant headers, Set-Cookie
 * and other per-exchange headers. The client of a private tab has caching off, so nothing of it reaches either store.
 */
class HttpCache(var memBytes: Long = 24L shl 20) {
    /** Directory for the disk copy (the app's private cache dir); null keeps the cache in memory only. */
    @Volatile var dir: File? = null
    var diskBytes = 64L shl 20

    class Entry(val url: String, val status: Int, val headers: Map<String, List<String>>, val body: ByteArray, val storedAt: Long, val freshUntil: Long) {
        fun header(n: String) = headers.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull()
        val etag get() = header("etag")
        val lastModified get() = header("last-modified")
        fun isFresh(now: Long) = now < freshUntil
        fun response() = Response(url, status, headers, body)
    }

    private val mem = LinkedHashMap<String, Entry>(64, 0.75f, true)
    private var memSize = 0L
    private val writer by lazy { Executors.newSingleThreadExecutor { r -> app.palladium.engine.page.Memory.guard(Thread(r, "palladium-cache")).also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } } }
    @Volatile private var diskSize = -1L   // unknown until the first write lists the directory

    fun get(url: String): Entry? {
        synchronized(this) { mem[url]?.let { return it } }
        val d = dir ?: return null
        val f = File(d, fileName(url))
        if (!f.exists()) return null
        val e = try { read(f, url) } catch (e: Exception) { f.delete(); null } ?: return null
        writer.execute { f.setLastModified(System.currentTimeMillis()) }   // recently used: evicted last
        remember(url, e)
        return e
    }

    /** Store [r] (a 200 to a GET of [url]) if HTTP allows it and it is worth keeping. */
    fun put(url: String, r: Response, now: Long) {
        if (!storable(r)) return
        val e = Entry(r.url, r.status, keep(r.headers), r.body, now, now + lifetime(r.headers, now))
        if (e.freshUntil <= now && e.etag == null && e.lastModified == null) return   // could never be reused
        remember(url, e)
        save(url, e)
    }

    /** A 304 answered a revalidation of [old]: same body, headers and freshness updated from [fresh]. */
    fun revalidated(url: String, old: Entry, fresh: Map<String, List<String>>, now: Long): Entry {
        val merged = LinkedHashMap(old.headers); for ((k, v) in keep(fresh)) { merged.keys.firstOrNull { it.equals(k, true) }?.let { merged.remove(it) }; merged[k] = v }
        val e = Entry(old.url, old.status, merged, old.body, now, now + lifetime(merged, now))
        remember(url, e); save(url, e)
        return e
    }

    /** Forgets the entries held in memory (the disk copies stay). */
    fun dropMemory() { synchronized(this) { mem.clear(); memSize = 0 } }

    fun clear() {
        synchronized(this) { mem.clear(); memSize = 0 }
        val d = dir ?: return
        writer.execute { d.listFiles()?.forEach { it.delete() }; diskSize = 0 }
    }

    /** Waits for pending disk writes (tests). */
    fun flush() { writer.submit {}.get() }

    private fun remember(url: String, e: Entry) {
        if (e.body.size > memBytes / 8) return
        synchronized(this) {
            mem.put(url, e)?.let { memSize -= it.body.size }
            memSize += e.body.size
            val it = mem.entries.iterator()
            while (memSize > memBytes && it.hasNext()) { val x = it.next(); memSize -= x.value.body.size; it.remove() }
        }
    }

    private fun save(url: String, e: Entry) {
        val d = dir ?: return
        if (e.body.size > diskBytes / 16) return
        writer.execute {
            try {
                d.mkdirs()
                if (diskSize < 0) diskSize = d.listFiles()?.sumOf { it.length() } ?: 0
                val f = File(d, fileName(url)); val old = if (f.exists()) f.length() else 0L
                val tmp = File(d, f.name + ".tmp")
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { o ->
                    o.writeInt(MAGIC); o.writeUTF(url); o.writeUTF(e.url); o.writeInt(e.status); o.writeLong(e.storedAt); o.writeLong(e.freshUntil)
                    val hs = e.headers.entries.flatMap { (k, vs) -> vs.map { k to it } }
                    o.writeInt(hs.size); for ((k, v) in hs) { o.writeUTF(k); o.writeUTF(v.take(8000)) }
                    o.writeInt(e.body.size); o.write(e.body)
                }
                if (!tmp.renameTo(f)) { tmp.delete(); return@execute }
                diskSize += f.length() - old
                if (diskSize > diskBytes) trim(d)
            } catch (x: Exception) {}
        }
    }

    /** Oldest-used files go first, down to 3/4 of the limit. */
    private fun trim(d: File) {
        val files = d.listFiles()?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        for (f in files) { if (size <= diskBytes * 3 / 4) break; size -= f.length(); f.delete() }
        diskSize = size
    }

    private fun read(f: File, url: String): Entry? = DataInputStream(BufferedInputStream(FileInputStream(f))).use { i ->
        if (i.readInt() != MAGIC || i.readUTF() != url) return null   // another URL with the same hash, or an old format
        val finalUrl = i.readUTF(); val status = i.readInt(); val stored = i.readLong(); val fresh = i.readLong()
        val hs = LinkedHashMap<String, MutableList<String>>()
        repeat(i.readInt()) { val k = i.readUTF(); hs.getOrPut(k) { ArrayList() }.add(i.readUTF()) }
        val n = i.readInt(); if (n < 0 || n > diskBytes) return null
        val body = ByteArray(n); i.readFully(body)
        Entry(finalUrl, status, hs, body, stored, fresh)
    }

    companion object {
        private const val MAGIC = 0x50414331   // "PAC1"
        /** Headers a cached copy keeps: none that belong to one exchange (cookies, encoding and length of the transfer). */
        private val KEEP = setOf("content-type", "cache-control", "expires", "date", "last-modified", "etag", "vary", "age", "content-disposition", "content-language", "access-control-allow-origin", "access-control-allow-credentials", "timing-allow-origin")
        /** Request headers that are the same for every request of one resource kind, so a response varying on them can be reused. */
        private val CONSTANT_VARY = setOf("accept-encoding", "accept", "user-agent", "accept-language", "origin")

        fun fileName(url: String): String = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(40)

        private fun keep(h: Map<String, List<String>>) = h.filterKeys { it.lowercase() in KEEP }

        private fun header(h: Map<String, List<String>>, n: String) = h.entries.firstOrNull { it.key.equals(n, true) }?.value?.joinToString(",")

        fun storable(r: Response): Boolean {
            if (r.status != 200) return false
            val cc = r.header("cache-control")?.lowercase() ?: ""
            if ("no-store" in cc) return false
            val vary = r.headers.entries.filter { it.key.equals("vary", true) }.flatMap { it.value }.flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (vary.any { it !in CONSTANT_VARY }) return false
            val mt = r.mimeType
            return mt.startsWith("image/") || mt.contains("css") || mt.contains("javascript") || mt.contains("ecmascript") || mt.contains("font") || mt == "application/wasm"
        }

        /** Freshness lifetime in ms: max-age (less Age), else Expires - Date, else 10% of the time since Last-Modified (at most a week). */
        fun lifetime(h: Map<String, List<String>>, now: Long): Long {
            val cc = header(h, "cache-control")?.lowercase() ?: ""
            if ("no-cache" in cc) return 0
            val age = (header(h, "age")?.trim()?.toLongOrNull() ?: 0) * 1000
            MAX_AGE.find(cc)?.let { return maxOf(0, it.groupValues[1].toLong().coerceAtMost(Int.MAX_VALUE.toLong()) * 1000 - age) }
            val date = header(h, "date")?.let { parseDate(it) } ?: now
            header(h, "expires")?.let { ex -> return maxOf(0, (parseDate(ex) ?: 0) - date) }
            header(h, "last-modified")?.let { parseDate(it) }?.let { lm -> return ((date - lm) / 10).coerceIn(0, 7L * 24 * 3600 * 1000) }
            return 0
        }

        fun parseDate(s: String): Long? = try { java.time.ZonedDateTime.parse(s.trim(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() } catch (e: Exception) { null }
    }
}

private val MAX_AGE = Regex("(?:^|[,\\s])max-age\\s*=\\s*\"?(\\d+)")
