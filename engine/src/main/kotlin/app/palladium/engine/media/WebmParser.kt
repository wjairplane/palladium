package app.palladium.engine.media

/**
 * WebM (EBML / Matroska subset) for MediaSource: Segment > Info, Tracks and Clusters of SimpleBlocks or BlockGroups.
 * Parsed as a flat stream: master elements that only hold more elements to read (Segment, Cluster, Tracks, TrackEntry, Video, Audio) are
 * entered without needing their end, so a cluster of unknown size (live) works the same; every other element must be complete to be read.
 */
class WebmParser(private val sink: SegmentParser.Sink) : SegmentParser {
    private var buf = ByteArray(1 shl 16)
    private var len = 0
    private var skip = 0L
    /** Stream offset of buf[0], and where the Tracks element ends (-1: not seen). */
    private var base = 0L
    private var tracksEnd = -1L

    private var timecodeScale = 1_000_000L
    private var durationTicks = 0.0
    private var clusterTime = 0L
    private class Tk(val number: Int) {
        var type = 0; var codecId = ""; var priv: ByteArray? = null; var w = 0; var h = 0; var rate = 48000.0; var channels = 1
        var delayNs = 0L; var preRollNs = 0L; var defaultDurNs = 0L
    }
    private val building = ArrayList<Tk>()
    private var cur: Tk? = null
    private val formats = HashMap<Int, TrackFormat>()
    private val defDur = HashMap<Int, Long>()
    private var announced = false

    override fun resetSegment() { len = 0; skip = 0; base = 0 }

    private companion object {
        const val EBML = 0x1A45DFA3L; const val SEGMENT = 0x18538067L; const val INFO = 0x1549A966L; const val TIMECODE_SCALE = 0x2AD7B1L; const val DURATION = 0x4489L
        const val TRACKS = 0x1654AE6BL; const val TRACK_ENTRY = 0xAEL; const val TRACK_NUMBER = 0xD7L; const val TRACK_TYPE = 0x83L; const val CODEC_ID = 0x86L; const val CODEC_PRIVATE = 0x63A2L
        const val VIDEO = 0xE0L; const val AUDIO = 0xE1L; const val PIXEL_W = 0xB0L; const val PIXEL_H = 0xBAL; const val SAMPLING = 0xB5L; const val CHANNELS = 0x9FL
        const val CODEC_DELAY = 0x56AAL; const val SEEK_PRE_ROLL = 0x56BBL; const val DEFAULT_DURATION = 0x23E383L
        const val CLUSTER = 0x1F43B675L; const val TC = 0xE7L; const val SIMPLE_BLOCK = 0xA3L; const val BLOCK_GROUP = 0xA0L; const val BLOCK = 0xA1L; const val BLOCK_DURATION = 0x9BL; const val REFERENCE = 0xFBL
        val ENTER = setOf(SEGMENT, TRACKS, TRACK_ENTRY, VIDEO, AUDIO, CLUSTER, INFO)
    }

    override fun feed(data: ByteArray, off: Int, len0: Int) {
        if (len + len0 > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + len0))
        System.arraycopy(data, off, buf, len, len0); len += len0
        var pos = 0
        while (true) {
            if (skip > 0) { val n = minOf(skip, (len - pos).toLong()).toInt(); pos += n; skip -= n; if (skip > 0) break }
            if (pos >= len) break
            // element id: 1 to 4 bytes, the length given by the leading zeros
            val b0 = u8(pos)
            val idLen = Integer.numberOfLeadingZeros(b0) - 24 + 1
            if (b0 == 0 || idLen > 4) throw DemuxError("not an EBML stream")
            if (len - pos < idLen + 1) break
            var id = 0L; for (k in 0 until idLen) id = (id shl 8) or u8(pos + k).toLong()
            val sz = pos + idLen
            val b1 = u8(sz)
            val sLen = Integer.numberOfLeadingZeros(b1) - 24 + 1
            if (b1 == 0 || sLen > 8) throw DemuxError("bad EBML size")
            if (len - sz < sLen) break
            var size = (b1 and (0xFF shr sLen)).toLong(); var unknown = (b1 and (0xFF shr sLen)) == (0xFF shr sLen)
            for (k in 1 until sLen) { val b = u8(sz + k); size = (size shl 8) or b.toLong(); if (b != 0xFF) unknown = false }
            val body = sz + sLen
            if (id == EBML && !unknown) { // header: skipped; a new init segment starts over
                announced = false; building.clear(); tracksEnd = -1; formats.clear(); defDur.clear(); cur = null
                val have = (len - body).toLong(); if (have >= size) pos = body + size.toInt() else { skip = size - have; pos = len }; continue
            }
            if (id in ENTER) {
                if (id == TRACK_ENTRY) { cur = Tk(0).also { building.add(it) } }
                if (id == TRACKS && !unknown) tracksEnd = base + body + size
                if (id == CLUSTER && !announced) announce()
                pos = body
                if (!announced && tracksEnd >= 0 && base + pos >= tracksEnd) announce()
                continue
            }
            if (unknown) throw DemuxError("an element of unknown size")
            if (id == BLOCK_GROUP || id == TIMECODE_SCALE || id == DURATION || id == TC || id == SIMPLE_BLOCK || (cur != null && id in TRACK_FIELDS)) {
                if (len - body < size) break   // wait for the whole element
                handle(id, body, size.toInt())
                pos = body + size.toInt()
            } else {
                // Cues, SeekHead, Tags, Void...: not needed
                val have = (len - body).toLong()
                if (have >= size) pos = body + size.toInt() else { skip = size - have; pos = len }
            }
            if (!announced && tracksEnd >= 0 && base + pos >= tracksEnd) announce()
        }
        if (pos > 0) { System.arraycopy(buf, pos, buf, 0, len - pos); len -= pos; base += pos }
        if (len == 0 && buf.size > (1 shl 20)) buf = ByteArray(1 shl 16)
    }

    private val TRACK_FIELDS = setOf(TRACK_NUMBER, TRACK_TYPE, CODEC_ID, CODEC_PRIVATE, PIXEL_W, PIXEL_H, SAMPLING, CHANNELS, CODEC_DELAY, SEEK_PRE_ROLL, DEFAULT_DURATION)

    private fun u8(p: Int) = buf[p].toInt() and 0xFF
    private fun uint(p: Int, n: Int): Long { var v = 0L; for (k in 0 until n) v = (v shl 8) or u8(p + k).toLong(); return v }

    private fun handle(id: Long, p: Int, n: Int) {
        val t = cur
        when (id) {
            TIMECODE_SCALE -> timecodeScale = uint(p, n)
            DURATION -> durationTicks = if (n == 4) java.lang.Float.intBitsToFloat(uint(p, 4).toInt()).toDouble() else java.lang.Double.longBitsToDouble(uint(p, 8))
            TC -> clusterTime = uint(p, n)
            TRACK_NUMBER -> t?.let { setNumber(it, uint(p, n).toInt()) }
            TRACK_TYPE -> t?.type = uint(p, n).toInt()
            CODEC_ID -> t?.codecId = String(buf, p, n, Charsets.US_ASCII).trimEnd('\u0000')
            CODEC_PRIVATE -> t?.priv = buf.copyOfRange(p, p + n)
            PIXEL_W -> t?.w = uint(p, n).toInt()
            PIXEL_H -> t?.h = uint(p, n).toInt()
            SAMPLING -> t?.rate = if (n == 4) java.lang.Float.intBitsToFloat(uint(p, 4).toInt()).toDouble() else java.lang.Double.longBitsToDouble(uint(p, 8))
            CHANNELS -> t?.channels = uint(p, n).toInt()
            CODEC_DELAY -> t?.delayNs = uint(p, n)
            SEEK_PRE_ROLL -> t?.preRollNs = uint(p, n)
            DEFAULT_DURATION -> t?.defaultDurNs = uint(p, n)
            SIMPLE_BLOCK -> block(p, n, null, 0L)
            BLOCK_GROUP -> blockGroup(p, n)
        }
    }

    private fun setNumber(t: Tk, n: Int) {
        // Tk.number is a val set at construction in the entry; replace the entry
        val i = building.indexOf(t); val nt = Tk(n).also { c -> c.type = t.type; c.codecId = t.codecId; c.priv = t.priv; c.w = t.w; c.h = t.h; c.rate = t.rate; c.channels = t.channels; c.delayNs = t.delayNs; c.preRollNs = t.preRollNs; c.defaultDurNs = t.defaultDurNs }
        if (i >= 0) building[i] = nt; cur = nt
    }

    private fun announce() {
        announced = true; cur = null
        val list = ArrayList<TrackFormat>()
        for (t in building) {
            val f = format(t) ?: continue
            formats[t.number] = f; list.add(f)
            if (t.defaultDurNs > 0) defDur[t.number] = t.defaultDurNs / 1000
        }
        if (list.isEmpty()) throw DemuxError("the init segment has no usable track")
        sink.tracks(list, if (durationTicks > 0) durationTicks * timecodeScale / 1e9 else 0.0)
    }

    private fun format(t: Tk): TrackFormat? {
        fun le(v: Long) = ByteArray(8).also { java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(v) }
        return when (t.codecId) {
            "V_VP9" -> TrackFormat(t.number, true, "video/x-vnd.on2.vp9", "vp09", t.w, t.h)
            "V_VP8" -> TrackFormat(t.number, true, "video/x-vnd.on2.vp8", "vp8", t.w, t.h)
            "V_AV1" -> TrackFormat(t.number, true, "video/av01", "av01", t.w, t.h, csd = t.priv?.let { p -> listOf(if (p.size > 4) p.copyOfRange(4, p.size) else p) } ?: emptyList())
            "A_OPUS" -> TrackFormat(t.number, false, "audio/opus", "opus", sampleRate = 48000, channels = t.channels, csd = listOf(t.priv ?: ByteArray(19), le(if (t.delayNs > 0) t.delayNs else 6_500_000L), le(if (t.preRollNs > 0) t.preRollNs else 80_000_000L)))
            "A_VORBIS" -> vorbis(t)
            else -> null
        }
    }

    /** Xiph-laced identification, comment and setup headers: MediaCodec takes the first and the third. */
    private fun vorbis(t: Tk): TrackFormat? {
        val p = t.priv ?: return null
        if (p.size < 3 || p[0].toInt() != 2) return null
        var q = 1; var l1 = 0; while (p[q].toInt() == -1) { l1 += 255; q++ }; l1 += p[q++].toInt() and 0xFF
        var l2 = 0; while (p[q].toInt() == -1) { l2 += 255; q++ }; l2 += p[q++].toInt() and 0xFF
        if (q + l1 + l2 > p.size) return null
        val id = p.copyOfRange(q, q + l1); val setup = p.copyOfRange(q + l1 + l2, p.size)
        return TrackFormat(t.number, false, "audio/vorbis", "vorbis", sampleRate = t.rate.toInt(), channels = t.channels, csd = listOf(id, setup))
    }

    private fun vint(p: Int): Pair<Long, Int> {
        val b = u8(p); val l = Integer.numberOfLeadingZeros(b) - 24 + 1
        var v = (b and (0xFF shr l)).toLong(); for (k in 1 until l) v = (v shl 8) or u8(p + k).toLong()
        return v to l
    }

    private fun blockGroup(p0: Int, n: Int) {
        var p = p0; val end = p0 + n
        var bp = -1; var bn = 0; var dur = 0L; var ref = false
        while (p < end) {
            val b0 = u8(p); val il = Integer.numberOfLeadingZeros(b0) - 24 + 1
            var id = 0L; for (k in 0 until il) id = (id shl 8) or u8(p + k).toLong()
            val (size, sl) = vint(p + il)
            val body = p + il + sl
            when (id) { BLOCK -> { bp = body; bn = size.toInt() }; BLOCK_DURATION -> dur = uint(body, size.toInt()); REFERENCE -> ref = true }
            p = body + size.toInt()
        }
        if (bp >= 0) block(bp, bn, !ref, dur)
    }

    private fun block(p: Int, n: Int, keyOverride: Boolean?, durTicks: Long) {
        val (num, l) = vint(p)
        val tn = num.toInt()
        val rel = (u8(p + l) shl 8 or u8(p + l + 1)).toShort().toInt()
        val flags = u8(p + l + 2)
        val lacing = (flags shr 1) and 3
        if (lacing != 0) throw DemuxError("laced blocks are not supported")
        val start = p + l + 3
        val data = buf.copyOfRange(start, p + n)
        val ticks = clusterTime + rel
        val us = ticks * timecodeScale / 1000
        val key = keyOverride ?: (flags and 0x80 != 0)
        val dur = if (durTicks > 0) durTicks * timecodeScale / 1000 else defDur[tn] ?: 0L
        if (formats.containsKey(tn)) sink.sample(tn, Sample(us, us, dur, key, data))
    }
}
