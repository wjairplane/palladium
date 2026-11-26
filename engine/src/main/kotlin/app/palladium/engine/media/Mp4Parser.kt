package app.palladium.engine.media

/**
 * ISO BMFF (fragmented MP4) for MediaSource: an init segment (`ftyp` + `moov`: tracks, codec setup) and media segments (`moof` + `mdat`).
 * Bytes may arrive in any pieces. A `moof` waits until the bytes its runs point at are here; `mdat` and other boxes are skipped as they pass.
 * H.264 and H.265 samples are rewritten from length-prefixed NAL units to start codes, as MediaCodec wants them.
 */
class Mp4Parser(private val sink: SegmentParser.Sink) : SegmentParser {
    private var buf = ByteArray(1 shl 16)
    private var len = 0
    /** Absolute stream offset of buf[0]. */
    private var base = 0L
    private var skip = 0L

    private class Trak(val id: Int, val timescale: Long, val format: TrackFormat, val nalSize: Int) {
        var defDur = 0L; var defSize = 0L; var defFlags = 0L
        var nextDts = -1L
    }
    private val traks = LinkedHashMap<Int, Trak>()

    override fun resetSegment() { len = 0; skip = 0; base = 0 }

    override fun feed(data: ByteArray, off: Int, len0: Int) {
        if (len + len0 > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + len0))
        System.arraycopy(data, off, buf, len, len0); len += len0
        var pos = 0
        while (true) {
            if (skip > 0) { val n = minOf(skip, (len - pos).toLong()).toInt(); pos += n; skip -= n; if (skip > 0) break }
            if (len - pos < 8) break
            var size = u32(pos); val type = fourcc(pos + 4); var hdr = 8
            if (size == 1L) { if (len - pos < 16) break; size = u64(pos + 8); hdr = 16 }
            else if (size == 0L) throw DemuxError("a box of unknown size")
            if (size < hdr) throw DemuxError("bad box size for $type")
            when (type) {
                "moov" -> { if (len - pos < size) break; parseMoov(pos + hdr, pos + size.toInt()); pos += size.toInt() }
                "moof" -> {
                    if (len - pos < size) break
                    val runs = parseMoof(pos, pos + hdr, pos + size.toInt())
                    // the data the runs point at, relative to the first byte of the moof
                    var need = size
                    for (r in runs) need = maxOf(need, r.dataEnd)
                    if (len - pos < need) break
                    emit(runs, pos)
                    pos += size.toInt()
                }
                else -> { val have = (len - pos).toLong(); if (have >= size) pos += size.toInt() else { skip = size - have; pos = len } }
            }
            if (pos >= len && skip == 0L) break
        }
        if (pos > 0) { System.arraycopy(buf, pos, buf, 0, len - pos); len -= pos; base += pos }
        if (len == 0 && buf.size > (1 shl 20)) buf = ByteArray(1 shl 16)
    }

    // ---------------------------------------------------------------- readers
    private fun u8(p: Int) = buf[p].toInt() and 0xFF
    private fun u16(p: Int) = (u8(p) shl 8) or u8(p + 1)
    private fun u32(p: Int) = ((u8(p).toLong() shl 24) or (u8(p + 1).toLong() shl 16) or (u8(p + 2).toLong() shl 8) or u8(p + 3).toLong())
    private fun s32(p: Int) = u32(p).toInt()
    private fun u64(p: Int) = (u32(p) shl 32) or u32(p + 4)
    private fun fourcc(p: Int) = String(buf, p, 4, Charsets.ISO_8859_1)

    /** Child boxes of [start, end): calls [f] with (type, payloadStart, boxEnd). */
    private inline fun children(start: Int, end: Int, f: (String, Int, Int) -> Unit) {
        var p = start
        while (p + 8 <= end) {
            var size = u32(p); val type = fourcc(p + 4); var hdr = 8
            if (size == 1L) { size = u64(p + 8); hdr = 16 } else if (size == 0L) size = (end - p).toLong()
            if (size < hdr || p + size > end) throw DemuxError("a box inside $type does not fit")
            f(type, p + hdr, p + size.toInt())
            p += size.toInt()
        }
    }

    // ---------------------------------------------------------------- moov
    private fun parseMoov(start: Int, end: Int) {
        val found = ArrayList<Trak>()
        var movieDur = 0.0
        val trex = HashMap<Int, LongArray>()
        children(start, end) { t, s, e ->
            when (t) {
                "mvhd" -> { val v = u8(s); val ts = if (v == 1) u32(s + 20) else u32(s + 12); val d = if (v == 1) u64(s + 24) else u32(s + 16); if (ts > 0) movieDur = d.toDouble() / ts }
                "trak" -> parseTrak(s, e)?.let { found.add(it) }
                "mvex" -> children(s, e) { t2, s2, _ -> if (t2 == "trex") trex[s32(s2 + 4)] = longArrayOf(u32(s2 + 12), u32(s2 + 16), u32(s2 + 20)) }
            }
        }
        if (found.isEmpty()) throw DemuxError("the init segment has no usable track")
        for (t in found) { trex[t.id]?.let { t.defDur = it[0]; t.defSize = it[1]; t.defFlags = it[2] } }
        traks.clear(); for (t in found) traks[t.id] = t
        sink.tracks(found.map { it.format }, movieDur)
    }

    private fun parseTrak(start: Int, end: Int): Trak? {
        var id = 0; var timescale = 0L; var handler = ""
        var format: TrackFormat? = null; var nalSize = 4
        children(start, end) { t, s, e ->
            if (t == "tkhd") { id = s32(s + if (u8(s) == 1) 20 else 12) }
            if (t == "mdia") children(s, e) { t2, s2, e2 ->
                when (t2) {
                    "mdhd" -> timescale = u32(s2 + if (u8(s2) == 1) 20 else 12)
                    "hdlr" -> handler = fourcc(s2 + 8)
                    "minf" -> children(s2, e2) { t3, s3, e3 -> if (t3 == "stbl") children(s3, e3) { t4, s4, e4 -> if (t4 == "stsd") { val r = parseStsd(id, handler, s4, e4); format = r?.first; nalSize = r?.second ?: 4 } } }
                }
            }
        }
        val f = format ?: return null
        if (timescale <= 0) throw DemuxError("a track without a timescale")
        return Trak(id, timescale, f, nalSize)
    }

    /** The first sample entry of a track: its codec and setup. Null for a codec we have no use for (text, metadata, encrypted). */
    private fun parseStsd(id: Int, handler: String, s: Int, e: Int): Pair<TrackFormat, Int>? {
        if (e - s < 16) return null
        val p = s + 8   // version/flags + entry count
        val size = u32(p).toInt(); val type = fourcc(p + 4)
        val end = minOf(e, p + size)
        if (type == "encv" || type == "enca") return null   // encrypted media is out of scope
        if (handler == "vide") {
            val w = u16(p + 8 + 24); val h = u16(p + 8 + 26)
            var csd = emptyList<ByteArray>(); var mime: String? = null; var cs = type; var nal = 4
            children(p + 8 + 78, end) { t, s2, e2 ->
                when (t) {
                    "avcC" -> { mime = "video/avc"; nal = (u8(s2 + 4) and 3) + 1; csd = avcCsd(s2); cs = "avc1." + hex(u8(s2 + 1)) + hex(u8(s2 + 2)) + hex(u8(s2 + 3)) }
                    "hvcC" -> { mime = "video/hevc"; nal = (u8(s2 + 21) and 3) + 1; csd = hevcCsd(s2); cs = "hvc1" }
                    "vpcC" -> { mime = "video/x-vnd.on2.vp9"; cs = "vp09" }
                    "av1C" -> { mime = "video/av01"; csd = listOf(buf.copyOfRange(s2 + 4, e2)); cs = "av01" }
                }
            }
            val m = mime ?: when (type) { "vp09" -> "video/x-vnd.on2.vp9"; "av01" -> "video/av01"; else -> return null }
            return TrackFormat(id, true, m, cs, w, h, csd = csd, annexB = m == "video/avc" || m == "video/hevc") to nal
        }
        if (handler == "soun") {
            val ch = u16(p + 8 + 16); val rate = u16(p + 8 + 24)
            var csd = emptyList<ByteArray>(); var mime: String? = null; var cs = type; var sr = rate; var chans = ch
            children(p + 8 + 28, end) { t, s2, e2 ->
                when (t) {
                    "esds" -> {
                        val (oti, asc) = esds(s2 + 4, e2)
                        mime = if (oti == 0x6B || oti == 0x69) "audio/mpeg" else "audio/mp4a-latm"; cs = if (oti == 0x6B || oti == 0x69) "mp3" else "mp4a.40.2"
                        if (asc != null) { csd = listOf(asc); aacParams(asc)?.let { sr = it[0]; chans = it[1] } }
                    }
                    "dOps" -> {
                        mime = "audio/opus"; cs = "opus"
                        val c = u8(s2 + 1); chans = c; val pre = u16(s2 + 2); val rateIn = u32(s2 + 4).toInt(); val gain = u16(s2 + 8); val map = u8(s2 + 10)
                        val head = java.nio.ByteBuffer.allocate(19 + (if (map != 0) 2 + c else 0)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        head.put("OpusHead".toByteArray()); head.put(1); head.put(c.toByte()); head.putShort(pre.toShort()); head.putInt(rateIn); head.putShort(gain.toShort()); head.put(map.toByte())
                        if (map != 0) { head.put(u8(s2 + 11).toByte()); head.put(u8(s2 + 12).toByte()); for (i in 0 until c) head.put(u8(s2 + 13 + i).toByte()) }
                        fun le(v: Long) = ByteArray(8).also { java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(v) }
                        csd = listOf(head.array(), le(pre * 1_000_000_000L / 48000), le(80_000_000L))
                        sr = 48000
                    }
                    "dfLa" -> { mime = "audio/flac"; cs = "flac" }
                }
            }
            val m = mime ?: return null
            return TrackFormat(id, false, m, cs, sampleRate = sr, channels = chans, csd = csd) to 4
        }
        return null
    }

    private fun hex(v: Int) = "%02x".format(v)
    private val SC = byteArrayOf(0, 0, 0, 1)

    private fun avcCsd(s: Int): List<ByteArray> {
        var p = s + 5
        var sps = ByteArray(0); var pps = ByteArray(0)
        val ns = u8(p) and 0x1F; p++
        repeat(ns) { val l = u16(p); p += 2; sps += SC + buf.copyOfRange(p, p + l); p += l }
        val np = u8(p); p++
        repeat(np) { val l = u16(p); p += 2; pps += SC + buf.copyOfRange(p, p + l); p += l }
        return listOf(sps, pps)
    }

    private fun hevcCsd(s: Int): List<ByteArray> {
        var p = s + 22
        val n = u8(p); p++
        var all = ByteArray(0)
        repeat(n) { p++; val c = u16(p); p += 2; repeat(c) { val l = u16(p); p += 2; all += SC + buf.copyOfRange(p, p + l); p += l } }
        return listOf(all)
    }

    /** The object type and the AudioSpecificConfig out of an `esds` payload (after version/flags). */
    private fun esds(s: Int, e: Int): Pair<Int, ByteArray?> {
        var p = s
        fun desc(): Pair<Int, Int>? {   // tag, length
            if (p >= e) return null
            val tag = u8(p++); var l = 0
            repeat(4) { val b = u8(p++); l = (l shl 7) or (b and 0x7F); if (b and 0x80 == 0) return tag to l }
            return tag to l
        }
        var oti = 0x40; var asc: ByteArray? = null
        val es = desc() ?: return oti to null
        if (es.first != 3) return oti to null
        p += 2; val fl = u8(p++)
        if (fl and 0x80 != 0) p += 2
        if (fl and 0x40 != 0) p += 1 + u8(p)
        if (fl and 0x20 != 0) p += 2
        val dc = desc() ?: return oti to null
        if (dc.first == 4) {
            oti = u8(p); p += 13
            val ds = desc()
            if (ds != null && ds.first == 5 && p + ds.second <= e) asc = buf.copyOfRange(p, p + ds.second)
        }
        return oti to asc
    }

    private val AAC_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    private fun aacParams(asc: ByteArray): IntArray? {
        if (asc.size < 2) return null
        val aot = (asc[0].toInt() and 0xFF) shr 3
        val idx = ((asc[0].toInt() and 7) shl 1) or ((asc[1].toInt() and 0xFF) shr 7)
        val ch = ((asc[1].toInt() and 0xFF) shr 3) and 0xF
        if (aot == 0 || idx >= AAC_RATES.size) return null
        return intArrayOf(AAC_RATES[idx], ch)
    }

    // ---------------------------------------------------------------- moof
    private class Run(val trak: Trak, val sizes: LongArray, val durs: LongArray, val flags: IntArray, val ctos: LongArray, val dataStart: Long, val dts: Long) {
        val dataEnd: Long get() = dataStart + sizes.sum()
    }

    private fun parseMoof(moofPos: Int, start: Int, end: Int): List<Run> {
        val runs = ArrayList<Run>()
        children(start, end) { t, s, e ->
            if (t == "traf") {
                var trackId = 0; var tfFlags = 0; var baseOff = -1L; var defDur = -1L; var defSize = -1L; var defFl = -1L; var tfdt = -1L
                val truns = ArrayList<Int>()
                children(s, e) { t2, s2, _ ->
                    when (t2) {
                        "tfhd" -> {
                            tfFlags = s32(s2) and 0xFFFFFF; trackId = s32(s2 + 4); var q = s2 + 8
                            if (tfFlags and 1 != 0) { baseOff = u64(q); q += 8 }
                            if (tfFlags and 2 != 0) q += 4
                            if (tfFlags and 8 != 0) { defDur = u32(q); q += 4 }
                            if (tfFlags and 0x10 != 0) { defSize = u32(q); q += 4 }
                            if (tfFlags and 0x20 != 0) { defFl = u32(q); q += 4 }
                        }
                        "tfdt" -> tfdt = if (u8(s2) == 1) u64(s2 + 4) else u32(s2 + 4)
                        "trun" -> truns.add(s2)
                    }
                }
                val trak = traks[trackId]
                if (trak != null) {
                    val dur0 = if (defDur >= 0) defDur else trak.defDur
                    val size0 = if (defSize >= 0) defSize else trak.defSize
                    val fl0 = if (defFl >= 0) defFl else trak.defFlags
                    var dts = if (tfdt >= 0) tfdt else if (trak.nextDts >= 0) trak.nextDts else 0L
                    // sample data is addressed from the first byte of the moof, or from the base offset the flags give
                    val dataBase = if (tfFlags and 1 != 0) baseOff - (base + moofPos) else 0L
                    var cursor = dataBase
                    for (s2 in truns) {
                        val flags = s32(s2) and 0xFFFFFF; val count = s32(s2 + 4); var q = s2 + 8
                        if (count < 0 || count > 1_000_000) throw DemuxError("a trun with $count samples")
                        if (flags and 1 != 0) { cursor = dataBase + s32(q); q += 4 }
                        var firstFl = -1L
                        if (flags and 4 != 0) { firstFl = u32(q); q += 4 }
                        val sizes = LongArray(count); val durs = LongArray(count); val fls = IntArray(count); val ctos = LongArray(count)
                        val ver = u8(s2)
                        for (i in 0 until count) {
                            durs[i] = if (flags and 0x100 != 0) { val v = u32(q); q += 4; v } else dur0
                            sizes[i] = if (flags and 0x200 != 0) { val v = u32(q); q += 4; v } else size0
                            fls[i] = if (flags and 0x400 != 0) { val v = u32(q); q += 4; v.toInt() } else if (i == 0 && firstFl >= 0) firstFl.toInt() else fl0.toInt()
                            ctos[i] = if (flags and 0x800 != 0) { val v = u32(q); q += 4; if (ver == 0) v else v.toInt().toLong() } else 0L
                        }
                        val run = Run(trak, sizes, durs, fls, ctos, cursor, dts)
                        runs.add(run); cursor = run.dataEnd; dts += durs.sum()
                    }
                }
            }
        }
        return runs
    }

    private fun emit(runs: List<Run>, moofPos: Int) {
        for (r in runs) {
            val ts = r.trak.timescale
            var p = moofPos + r.dataStart.toInt(); var dts = r.dts
            for (i in r.sizes.indices) {
                val size = r.sizes[i].toInt()
                if (size < 0 || p + size > len) throw DemuxError("a sample runs past the data")
                val data = if (r.trak.format.annexB) toAnnexB(p, size, r.trak.nalSize) else buf.copyOfRange(p, p + size)
                val key = r.flags[i] and 0x10000 == 0
                sink.sample(r.trak.id, Sample((dts + r.ctos[i]) * 1_000_000L / ts, dts * 1_000_000L / ts, r.durs[i] * 1_000_000L / ts, key, data))
                dts += r.durs[i]; p += size
            }
            r.trak.nextDts = dts
        }
    }

    /** NAL units with [nalSize]-byte lengths to start codes. */
    private fun toAnnexB(p: Int, size: Int, nalSize: Int): ByteArray {
        if (nalSize == 4) {
            val out = buf.copyOfRange(p, p + size)
            var q = 0
            while (q + 4 <= size) {
                val l = ((out[q].toLong() and 0xFF) shl 24) or ((out[q + 1].toLong() and 0xFF) shl 16) or ((out[q + 2].toLong() and 0xFF) shl 8) or (out[q + 3].toLong() and 0xFF)
                out[q] = 0; out[q + 1] = 0; out[q + 2] = 0; out[q + 3] = 1
                if (q + 4L + l > size) throw DemuxError("a NAL unit runs past its sample")
                q += 4 + l.toInt()
            }
            return out
        }
        val out = java.io.ByteArrayOutputStream(size + 16)
        var q = p
        while (q + nalSize <= p + size) {
            var l = 0L; for (k in 0 until nalSize) l = (l shl 8) or u8(q + k).toLong()
            q += nalSize
            if (q + l > p + size) throw DemuxError("a NAL unit runs past its sample")
            out.write(SC); out.write(buf, q, l.toInt()); q += l.toInt()
        }
        return out.toByteArray()
    }
}
