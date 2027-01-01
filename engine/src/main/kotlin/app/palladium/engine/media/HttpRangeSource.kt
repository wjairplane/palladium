package app.palladium.engine.media

import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request

/**
 * The bytes of a progressive media file, fetched through the page's own [HttpClient] (cookies, headers and referrer rules of the page) with
 * `Range` requests of at most [BLOCK] bytes. Blocks stay in memory up to [MAX_BLOCKS] (least recently used go first and are fetched again if needed),
 * and background workers read ahead of the player. A server that ignores `Range` and sends the whole file is kept whole (up to [WHOLE_MAX]).
 */
class HttpRangeSource private constructor(
    private val http: HttpClient, private val url: String, private val referrer: String?, private val policy: String, private val dest: String,
) : ByteSource {
    @Volatile override var size = -1L; private set
    @Volatile override var contentType = ""; private set
    private val blocks = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ByteArray>): Boolean = !whole && this.size > MAX_BLOCKS
    }
    @Volatile private var whole = false
    @Volatile private var closed = false
    private val readers = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()   // threads inside a network request now
    /** One lock per block: the player, the read-ahead and the tail prefetch fetch different blocks at the same time, never the same one twice. */
    private val blockLocks = java.util.concurrent.ConcurrentHashMap<Long, Any>()
    @Volatile var fetchMs = 0L; private set
    private var nextBlock = 0L
    private var wantStart = 0L
    private var wantEnd = 0L
    private var readAhead = 0L
    private val workers = LinkedHashSet<Thread>()
    private val pending = HashSet<Long>()
    @Volatile var requests = 0; private set
    @Volatile var bytesFetched = 0L; private set
    @Volatile private var maxEnd = 0L

    private fun request(start: Long, endIncl: Long) = Request(url, "GET", mapOf("Range" to "bytes=$start-$endIncl", "Accept" to "*/*", "Accept-Encoding" to "identity;q=1, *;q=0"), null, referrer,
        credentials = true, mode = "no-cors", destination = dest, referrerPolicy = policy)

    // Only the first range blocks open(). Split the first MiB so extraction and tail prefetch
    // can start early, while keeping subsequent ranges aligned and the metadata preload budget intact.
    // Fixed once the opening 206 tells us the length. Split a large last block so reading
    // an index near EOF does not have to wait for a full MiB of unrelated media bytes.
    private var tailStart = Long.MAX_VALUE
    private var tailIndex = Long.MAX_VALUE - 1
    private fun blockAt(pos: Long) = when {
        pos < HEAD -> 0L
        pos >= tailStart -> tailIndex
        else -> 1 + pos / BLOCK
    }
    private fun startOf(idx: Long) = when (idx) {
        0L -> 0L
        1L -> HEAD
        tailIndex -> tailStart
        tailIndex + 1 -> size
        else -> (idx - 1) * BLOCK
    }

    /** Fetches block [idx] and stores it. Returns false past the end. */
    private fun fetch(idx: Long): Boolean {
        synchronized(blockLocks.computeIfAbsent(idx) { Any() }) {
            if (closed) throw java.io.IOException("closed")
            if (synchronized(blocks) { blocks.containsKey(idx) }) return true
            val start = startOf(idx)
            if (size in 0..start) return false
            val me = Thread.currentThread(); readers.add(me)
            val t0 = System.nanoTime()
            val r = try { http.fetch(request(start, startOf(idx + 1) - 1)) } finally { readers.remove(me) }
            val elapsed = (System.nanoTime() - t0) / 1_000_000
            synchronized(blocks) {
                fetchMs += elapsed
                requests++
                if (r.status == 206 || r.status == 200) bytesFetched += r.body.size
                if (r.status == 206) maxEnd = maxOf(maxEnd, start + r.body.size)
            }
            when (r.status) {
                206 -> {
                    val total = r.header("content-range")?.substringAfter('/', "")?.trim()?.toLongOrNull()
                    if (total != null) size = total
                    if (contentType.isEmpty()) contentType = r.header("content-type") ?: ""
                    // the server may send a different length than asked: keep what came, as a block when it is whole
                    synchronized(blocks) { if (!closed) blocks[idx] = r.body }
                    return r.body.isNotEmpty()
                }
                200 -> {
                    if (r.body.size > WHOLE_MAX) throw java.io.IOException("the server ignores Range and the file is large")
                    size = r.body.size.toLong(); if (contentType.isEmpty()) contentType = r.header("content-type") ?: ""
                    synchronized(blocks) {
                        if (closed) return false
                        whole = true
                        var i = 0L
                        while (startOf(i) < size) {
                            blocks[i] = r.body.copyOfRange(startOf(i).toInt(), minOf(startOf(i + 1), size).toInt())
                            i++
                        }
                    }
                    return start < size
                }
                416 -> { if (size < 0) size = maxEnd; return false }   // past the end: the file is as long as what was read
                else -> throw java.io.IOException("HTTP ${r.status}")
            }
        }
    }

    override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos < 0 || (size >= 0 && pos >= size)) return -1
        extendReadAhead(pos)
        val idx = blockAt(pos)
        var b = synchronized(blocks) { blocks[idx] }
        if (b == null) {
            if (!fetch(idx)) return -1
            b = synchronized(blocks) { blocks[idx] } ?: return -1
            resumeReadAhead(pos, idx)
        }
        val inBlock = (pos - startOf(idx)).toInt()
        if (inBlock >= b.size) return -1
        val n = minOf(len, b.size - inBlock)
        System.arraycopy(b, inBlock, buf, off, n)
        return n
    }

    override fun describe(): String = "$requests range requests, ${bytesFetched / 1024} KB, ${fetchMs} ms in the network"

    private fun prefetchTail() {
        val sz = size
        if (whole || sz <= BLOCK * 2 || closed) return
        val last = blockAt(sz - 1)
        if (sz - startOf(last) > 2 * TAIL) {
            tailIndex = last + 1
            tailStart = sz - TAIL
        }
        warmBlock(blockAt(sz - 1), "tail")
    }

    private fun warmBlock(idx: Long, label: String) {
        Thread({ try { fetch(idx) } catch (e: Exception) {} }, "palladium-media-$label").also { it.isDaemon = true; it.start() }
    }

    override fun cached(): List<LongArray> {
        val keys = synchronized(blocks) { blocks.entries.map { it.key to it.value.size }.sortedBy { it.first } }
        val out = ArrayList<LongArray>()
        for ((i, n) in keys) {
            val s = startOf(i); val e = s + n
            if (out.isNotEmpty() && out.last()[1] == s) out.last()[1] = e else out.add(longArrayOf(s, e))
        }
        return out
    }

    @Synchronized
    override fun prefetch(pos: Long, bytes: Long) {
        if (closed || whole || pos < 0 || bytes <= 0) return
        val end = pos + bytes.coerceAtMost(Long.MAX_VALUE - pos)
        if (pos < wantStart || pos >= wantEnd) {
            wantStart = pos
            nextBlock = blockAt(pos)
        } else if (end <= wantEnd) return
        wantEnd = end
        readAhead = if (bytes > 2 * BLOCK) minOf(bytes, PLAYBACK_READ_AHEAD) else 0L
        startWorkers()
    }

    @Synchronized
    private fun resumeReadAhead(pos: Long, idx: Long) {
        // If playback reads outside an exhausted window (for example after a seek),
        // resume near that read. Ignore EOF/index probes and keep in-flight reads useful.
        if (closed || whole || readAhead == 0L || workers.isNotEmpty() || pos in wantStart until wantEnd) return
        if (size >= 0 && idx == blockAt(size - 1)) return
        wantStart = pos
        wantEnd = pos + readAhead.coerceAtMost(Long.MAX_VALUE - pos)
        nextBlock = idx + 1
        startWorkers()
    }

    @Synchronized
    private fun extendReadAhead(pos: Long) {
        // Tail/index probes may jump far ahead. Only consumption near the end of the active
        // playback window extends it. Metadata preload never extends itself.
        if (closed || whole || readAhead == 0L || pos >= wantEnd || wantEnd - pos > 2 * BLOCK || pos >= tailStart) return
        if (size >= 0 && wantEnd >= size) return
        wantStart = maxOf(wantStart, pos - readAhead)
        wantEnd = pos + readAhead.coerceAtMost(Long.MAX_VALUE - pos)
        startWorkers()
    }

    /** Called under the source lock. Metadata needs one worker, playback keeps two requests in flight. */
    private fun startWorkers() {
        val count = if (readAhead > 0 || wantEnd - startOf(nextBlock) >= 2 * BLOCK) 2 else 1
        while (workers.size < count && startOf(nextBlock) < wantEnd) {
            val t = Thread({ fetchAhead() }, "palladium-media-fetch").also { it.isDaemon = true }
            workers.add(t)
            t.start()
        }
    }

    @Synchronized
    private fun claimBlock(): Long? {
        while (!closed && !whole) {
            val start = startOf(nextBlock)
            if (start >= wantEnd || (size >= 0 && start >= size)) break
            val idx = nextBlock++
            if (!synchronized(blocks) { blocks.containsKey(idx) } && pending.add(idx)) return idx
        }
        workers.remove(Thread.currentThread())
        return null
    }

    private fun fetchAhead() {
        try {
            while (true) {
                val next = claimBlock() ?: return
                try { if (!fetch(next)) return }
                finally { synchronized(this) { pending.remove(next) } }
            }
        } catch (_: java.io.IOException) {
            // A foreground reader can retry a failed prefetch if it needs the bytes.
        } catch (_: InterruptedException) {
        } finally { synchronized(this) { workers.remove(Thread.currentThread()) } }
    }

    override fun close() {
        closed = true
        val running = synchronized(this) { workers.toList() }
        for (t in running) { t.interrupt(); http.abort(t) }
        for (r in readers) http.abort(r)   // a read the player is waiting in ends now
        synchronized(blocks) { blocks.clear() }
    }

    companion object {
        private const val TAIL = 128L * 1024
        private const val HEAD = 256L * 1024
        const val BLOCK = 1024L * 1024
        private const val PLAYBACK_READ_AHEAD = 4 * BLOCK
        const val MAX_BLOCKS = 24
        const val WHOLE_MAX = 64 * 1024 * 1024

        /** Fetches the first block (blocking); throws [java.io.IOException] if the resource cannot be read. */
        fun open(http: HttpClient, url: String, referrer: String?, policy: String = "", dest: String = "video"): HttpRangeSource {
            val s = HttpRangeSource(http, url, referrer, policy, dest)
            if (!s.fetch(0)) throw java.io.IOException("empty resource")
            s.prefetchTail()
            return s
        }
    }
}
