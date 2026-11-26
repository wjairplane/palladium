package app.palladium.engine.media

/**
 * Media Source Extensions, the engine half: the coded frames a page appended, kept per track and sorted by decode time, with the buffered
 * ranges, range removal and the memory quota. The JS half (MediaSource, SourceBuffer, events and promises of the spec) is media-prelude.js.
 * Players read samples through [MseStream].
 */
class TrackBuffer(val format: TrackFormat) {
    private val list = ArrayList<Sample>()
    @Volatile var bytes = 0L; private set

    val size: Int @Synchronized get() = list.size

    /** Index of the first sample whose decode time is >= [dts]. */
    private fun lower(dts: Long): Int {
        var lo = 0; var hi = list.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (list[m].dtsUs < dts) lo = m + 1 else hi = m }
        return lo
    }

    @Synchronized fun add(s: Sample) {
        val i = if (list.isEmpty() || s.dtsUs > list[list.size - 1].dtsUs) list.size else lower(s.dtsUs)
        if (i < list.size && list[i].dtsUs == s.dtsUs) { bytes -= list[i].data.size; list[i] = s }
        else list.add(i, s)
        bytes += s.data.size
        if (i > 0) { val p = list[i - 1]; if (p.durUs <= 0 || p.endUs > s.ptsUs + 1_000_000) p.durUs = (s.dtsUs - p.dtsUs).coerceAtLeast(1) }
        if (s.durUs <= 0) s.durUs = if (i > 0) list[i - 1].durUs.coerceAtLeast(1) else 33_333
    }

    /** Removes the coded frames decoded in [startUs, endUs) and the ones that depend on them (up to the next key frame). */
    @Synchronized fun remove(startUs: Long, endUs: Long) {
        val lo = lower(startUs); var hi = lower(endUs)
        while (hi < list.size && !list[hi].key) hi++
        if (lo >= hi) return
        val sub = list.subList(lo, hi)
        for (s in sub) bytes -= s.data.size
        sub.clear()
    }

    /** Presentation-time ranges that hold data, as [start, end) in microseconds. Gaps shorter than a couple of frames do not split a range. */
    @Synchronized fun ranges(): List<LongArray> {
        val out = ArrayList<LongArray>()
        var cs = 0L; var ce = 0L; var open = false
        for (s in list) {
            val tol = maxOf(40_000L, s.durUs * 2)
            if (open && s.ptsUs <= ce + tol) { if (s.endUs > ce) ce = s.endUs; if (s.ptsUs < cs) cs = s.ptsUs }
            else { if (open) out.add(longArrayOf(cs, ce)); cs = s.ptsUs; ce = s.endUs; open = true }
        }
        if (open) out.add(longArrayOf(cs, ce))
        return out
    }

    /** The sample decoded right after the one with decode time [dtsUs] (the first one for a negative time), or null if none is buffered yet. */
    @Synchronized fun after(dtsUs: Long): Sample? { val i = if (dtsUs < 0) 0 else lower(dtsUs + 1); return list.getOrNull(i) }

    /** Decode time of the last key frame that is presented at or before [ptsUs]; the first sample's if none; null if empty. */
    @Synchronized fun keyBefore(ptsUs: Long): Long? {
        var best: Sample? = null
        for (s in list) { if (!s.key) continue; if (s.ptsUs <= ptsUs) best = s else break }
        return (best ?: list.firstOrNull { it.key })?.dtsUs
    }

    /** True if some buffered range contains [ptsUs] (edges inclusive). */
    @Synchronized fun covers(ptsUs: Long, slackUs: Long = 1000): Boolean = ranges().any { ptsUs >= it[0] - slackUs && ptsUs <= it[1] }

    @Synchronized fun clear() { list.clear(); bytes = 0 }
    @Synchronized fun lastEndUs(): Long = list.maxOfOrNull { it.endUs } ?: 0L
}

/** What a player reads: the tracks of a MediaSource and whether more data can still come. */
interface MseStream {
    fun videoTrack(): TrackBuffer?
    fun audioTrack(): TrackBuffer?
    /** `MediaSource.duration` in seconds (NaN until known). */
    val durationSec: Double
    /** `endOfStream()` was called: no more data comes. */
    val ended: Boolean
    /** True once every SourceBuffer that was added has received its init segment (its tracks are known). */
    fun initDone(): Boolean
    /** Ranges all tracks have, in seconds. */
    fun buffered(): List<DoubleArray>
    /** [l] runs when samples or tracks change; any thread. */
    fun addListener(l: () -> Unit)
    fun removeListener(l: () -> Unit)
}

class QuotaExceeded : Exception("The SourceBuffer is full")

/** One SourceBuffer: a parser for its container and the track buffers its init segment announced. */
class MseSourceBuffer(val id: Int, val type: MediaType, private val owner: MseMediaSource) : SegmentParser.Sink {
    private val webm = type.mime.endsWith("/webm")
    private val parser: SegmentParser = if (webm) WebmParser(this) else Mp4Parser(this)
    @Volatile var timestampOffsetUs = 0L
    @Volatile var appendWindowStartUs = 0L
    @Volatile var appendWindowEndUs = Long.MAX_VALUE
    private val buffers = LinkedHashMap<Int, TrackBuffer>()
    @Volatile var initReceived = false; private set
    private val pending = LinkedHashMap<Int, ArrayList<Sample>>()

    fun trackBuffers(): List<TrackBuffer> = synchronized(buffers) { buffers.values.toList() }

    /** Parses [data] (the media thread, one append at a time) and adds the frames. Throws [DemuxError] when the bytes are not valid. */
    fun append(data: ByteArray) {
        pending.clear()
        try { parser.feed(data) } catch (e: DemuxError) { parser.resetSegment(); pending.clear(); throw e }
        commit()
    }

    fun abort() { parser.resetSegment(); pending.clear() }

    override fun tracks(list: List<TrackFormat>, durationSec: Double) {
        synchronized(buffers) {
            val keep = HashMap<Int, TrackBuffer>(buffers); buffers.clear()
            for (f in list) buffers[f.trackId] = keep[f.trackId]?.takeIf { it.format.codecMime == f.codecMime && it.format.width == f.width && it.format.height == f.height && it.format.sampleRate == f.sampleRate }?.let { it } ?: TrackBuffer(f)
        }
        initReceived = true
        owner.initSegment(this, durationSec)
    }

    override fun sample(trackId: Int, s: Sample) { pending.getOrPut(trackId) { ArrayList() }.add(s) }

    private fun commit() {
        for ((id, samples) in pending) {
            val tb = synchronized(buffers) { buffers[id] } ?: continue
            val off = timestampOffsetUs
            val fit = ArrayList<Sample>(samples.size)
            for (s in samples) { val t = s.shifted(off); if (t.ptsUs >= appendWindowStartUs && t.ptsUs < appendWindowEndUs) fit.add(t) }
            if (fit.isEmpty()) continue
            val lo = fit.minOf { it.dtsUs }; val hi = fit.maxOf { it.endUs }
            tb.remove(lo, hi)
            for (s in fit) tb.add(s)
        }
        pending.clear()
        owner.changed()
    }

    fun remove(startUs: Long, endUs: Long) { for (tb in trackBuffers()) tb.remove(startUs, endUs); owner.changed() }

    /** Ranges of this buffer in seconds: the intersection of its tracks (a track without data counts as empty). */
    fun buffered(): List<DoubleArray> {
        val per = trackBuffers().map { it.ranges() }
        return intersect(per).map { doubleArrayOf(it[0] / 1e6, it[1] / 1e6) }
    }
    val bytes: Long get() = trackBuffers().sumOf { it.bytes }

    companion object {
        fun intersect(per: List<List<LongArray>>): List<LongArray> {
            if (per.isEmpty()) return emptyList()
            var acc = per[0]
            for (i in 1 until per.size) {
                val out = ArrayList<LongArray>(); val b = per[i]
                var x = 0; var y = 0
                while (x < acc.size && y < b.size) {
                    val s = maxOf(acc[x][0], b[y][0]); val e = minOf(acc[x][1], b[y][1])
                    if (s < e) out.add(longArrayOf(s, e))
                    if (acc[x][1] < b[y][1]) x++ else y++
                }
                acc = out
            }
            return acc
        }
    }
}

/** A MediaSource: its SourceBuffers, duration and state. */
class MseMediaSource(val id: Int) : MseStream {
    @Volatile var readyState = "closed"
    @Volatile override var durationSec = Double.NaN
    @Volatile override var ended = false; private set
    private val sbs = ArrayList<MseSourceBuffer>()
    private var nextId = 1
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    /** The playback position, for dropping data that was played long ago when the quota is reached. */
    @Volatile var playheadSec: () -> Double = { 0.0 }
    /** Called when an init segment gave a duration the page has not set. */
    @Volatile var onInit: ((MseSourceBuffer, Double) -> Unit)? = null

    fun buffers(): List<MseSourceBuffer> = synchronized(sbs) { sbs.toList() }

    fun addBuffer(type: MediaType): MseSourceBuffer = synchronized(sbs) {
        if (sbs.size >= MAX_BUFFERS) throw IllegalStateException("too many SourceBuffers")
        MseSourceBuffer(id * 1000 + nextId++, type, this).also { sbs.add(it) }
    }
    fun removeBuffer(b: MseSourceBuffer) { synchronized(sbs) { sbs.remove(b) }; b.trackBuffers().forEach { it.clear() }; changed() }

    fun setEnded(v: Boolean) { ended = v; changed() }

    internal fun initSegment(b: MseSourceBuffer, durationSec: Double) { onInit?.invoke(b, durationSec); changed() }
    internal fun changed() { for (l in listeners) l() }
    override fun addListener(l: () -> Unit) { listeners.add(l) }
    override fun removeListener(l: () -> Unit) { listeners.remove(l) }

    override fun videoTrack(): TrackBuffer? = buffers().flatMap { it.trackBuffers() }.firstOrNull { it.format.video }
    override fun audioTrack(): TrackBuffer? = buffers().flatMap { it.trackBuffers() }.firstOrNull { !it.format.video }

    override fun initDone(): Boolean = buffers().let { b -> b.isNotEmpty() && b.all { it.initReceived } }

    val totalBytes: Long get() = buffers().sumOf { it.bytes }

    /** Makes room for [incoming] bytes by dropping data played more than [keepBehindSec] ago; throws [QuotaExceeded] if it still does not fit. */
    fun reserve(incoming: Long, keepBehindSec: Double = 10.0) {
        if (totalBytes + incoming <= QUOTA) return
        val cut = ((playheadSec() - keepBehindSec) * 1e6).toLong()
        if (cut > 0) for (b in buffers()) for (tb in b.trackBuffers()) tb.remove(0, cut)
        if (totalBytes + incoming > QUOTA) throw QuotaExceeded()
        changed()
    }

    /** What a page sees as `video.buffered`: the ranges every track has (the union of buffers that each have one track), ended streams reach the duration. */
    override fun buffered(): List<DoubleArray> {
        val per = buffers().map { it.buffered() }
        if (per.isEmpty()) return emptyList()
        val us = per.map { l -> l.map { longArrayOf((it[0] * 1e6).toLong(), (it[1] * 1e6).toLong()) } }
        var r = MseSourceBuffer.intersect(us).map { doubleArrayOf(it[0] / 1e6, it[1] / 1e6) }
        // an ended stream reaches the duration (the last frame's end can fall a little short of it)
        if (ended && r.isNotEmpty() && !durationSec.isNaN() && Math.abs(durationSec - r.last()[1]) < 1.5) r = r.dropLast(1) + doubleArrayOf(r.last()[0], durationSec)
        return r
    }

    companion object {
        const val QUOTA = 96L shl 20
        const val MAX_BUFFERS = 6
    }
}
