package app.palladium.engine

import app.palladium.engine.media.*
import kotlin.test.*

/** The fragmented-MP4 and WebM parsers MediaSource feeds, on small files made with ffmpeg. */
class MediaDemuxTest {
    private fun parseMp4(chunk: Int): MediaFixtures.Collector {
        val d = MediaFixtures.bytes("frag-av.mp4")
        val c = MediaFixtures.Collector(); val p = Mp4Parser(c)
        var i = 0; while (i < d.size) { val n = minOf(chunk, d.size - i); p.feed(d, i, n); i += n }
        return c
    }

    @Test fun mp4InitSegmentGivesTheTracksAndTheirCodecSetup() {
        val c = parseMp4(Int.MAX_VALUE)
        assertEquals(1, c.inits)
        val v = c.formats.single { it.video }; val a = c.formats.single { !it.video }
        assertEquals("video/avc", v.codecMime); assertEquals(160, v.width); assertEquals(90, v.height)
        assertTrue(v.codecString.startsWith("avc1."), v.codecString)
        assertEquals(2, v.csd.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 1), v.csd[0].copyOf(4)); assertEquals(0x67, v.csd[0][4].toInt() and 0x7F or 0x60 and 0x67)   // SPS
        assertEquals(0x68, v.csd[1][4].toInt() and 0xFF)   // PPS
        assertTrue(v.annexB)
        assertEquals("audio/mp4a-latm", a.codecMime); assertEquals(22050, a.sampleRate); assertEquals(1, a.channels); assertEquals(1, a.csd.size)
    }

    @Test fun mp4MediaSegmentsGiveTimedSamplesWithKeyFramesAndAnnexBNalUnits() {
        val c = parseMp4(Int.MAX_VALUE)
        val v = c.samples[c.formats.single { it.video }.trackId]!!; val a = c.samples[c.formats.single { !it.video }.trackId]!!
        assertEquals(20, v.size)
        assertEquals(0L, v[0].dtsUs); assertEquals(146_484L, v[1].dtsUs)   // 1500 ticks of 1/10240 s, as ffprobe reads them
        assertEquals(listOf(0, 10), v.withIndex().filter { it.value.key }.map { it.index })
        for (s in v) assertContentEquals(byteArrayOf(0, 0, 0, 1), s.data.copyOf(4), "a NAL start code")
        assertTrue(a.size in 40..46, "audio samples: ${a.size}")
        assertTrue(a.all { it.key })
        assertEquals(1_000_000L * 1024 / 22050, a[0].durUs)
        // times only go forward
        for (i in 1 until v.size) assertTrue(v[i].dtsUs > v[i - 1].dtsUs)
    }

    @Test fun mp4BytesInAnyPiecesGiveTheSameSamples() {
        val whole = parseMp4(Int.MAX_VALUE); val tiny = parseMp4(7); val mid = parseMp4(1000)
        for (c in listOf(tiny, mid)) {
            assertEquals(whole.formats.size, c.formats.size)
            for ((id, l) in whole.samples) {
                val o = c.samples[id]!!
                assertEquals(l.size, o.size)
                for (i in l.indices) { assertEquals(l[i].dtsUs, o[i].dtsUs); assertContentEquals(l[i].data, o[i].data) }
            }
        }
    }

    @Test fun mp4SegmentsAppendedOneAtATimeAfterTheInitSegment() {
        val d = MediaFixtures.bytes("frag-av.mp4")
        val c = MediaFixtures.Collector(); val p = Mp4Parser(c)
        p.feed(MediaFixtures.mp4Init(d)); assertEquals(1, c.inits); assertTrue(c.samples.isEmpty())
        val segs = MediaFixtures.mp4Segments(d); assertEquals(2, segs.size)
        p.feed(segs[0]); val vid = c.formats.single { it.video }.trackId
        assertEquals(10, c.samples[vid]!!.size)
        p.feed(segs[1]); assertEquals(20, c.samples[vid]!!.size)
        assertEquals(1_046_484L, c.samples[vid]!![10].dtsUs)   // the second fragment's own start time (tfdt 10716 / 10240)
    }

    @Test fun mp4RejectsAnUnknownSizeBox() {
        val c = MediaFixtures.Collector(); val p = Mp4Parser(c)
        assertFailsWith<DemuxError> { p.feed(byteArrayOf(0, 0, 0, 0, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 1, 2, 3)) }
    }

    private fun parseWebm(chunk: Int): MediaFixtures.Collector {
        val d = MediaFixtures.bytes("av.webm")
        val c = MediaFixtures.Collector(); val p = WebmParser(c)
        var i = 0; while (i < d.size) { val n = minOf(chunk, d.size - i); p.feed(d, i, n); i += n }
        return c
    }

    @Test fun webmTracksAndSamples() {
        val c = parseWebm(Int.MAX_VALUE)
        assertEquals(1, c.inits)
        val v = c.formats.single { it.video }; val a = c.formats.single { !it.video }
        assertEquals("video/x-vnd.on2.vp9", v.codecMime); assertEquals(160, v.width); assertEquals(90, v.height)
        assertEquals("audio/opus", a.codecMime); assertEquals(1, a.channels); assertEquals(3, a.csd.size)
        assertEquals("OpusHead", String(a.csd[0], 0, 8))
        val vs = c.samples[v.trackId]!!; val aus = c.samples[a.trackId]!!
        assertEquals(20, vs.size)
        assertTrue(vs[0].key); assertTrue(vs.count { it.key } >= 2)
        assertTrue(aus.size >= 90, "opus frames: ${aus.size}")
        for (i in 1 until vs.size) assertTrue(vs[i].ptsUs > vs[i - 1].ptsUs)
        assertEquals(c.duration > 1.9, true, "duration ${c.duration}")
    }

    @Test fun webmBytesInAnyPiecesGiveTheSameSamples() {
        val whole = parseWebm(Int.MAX_VALUE); val tiny = parseWebm(13)
        assertEquals(whole.samples.keys, tiny.samples.keys)
        for ((id, l) in whole.samples) { val o = tiny.samples[id]!!; assertEquals(l.size, o.size); for (i in l.indices) assertContentEquals(l[i].data, o[i].data) }
        assertEquals(1, tiny.inits)
    }

    @Test fun webmRejectsBytesThatAreNotEbml() {
        val p = WebmParser(MediaFixtures.Collector())
        assertFailsWith<DemuxError> { p.feed(ByteArray(16)) }
    }
}
