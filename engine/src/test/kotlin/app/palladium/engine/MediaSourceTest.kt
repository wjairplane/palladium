package app.palladium.engine

import app.palladium.engine.media.*
import kotlin.test.*

/** MediaSource buffers: append, buffered ranges, remove, offsets, quota; and what `canPlayType` / `isTypeSupported` answer. */
class MediaSourceTest {
    private val mp4 = MediaFixtures.bytes("frag-av.mp4")
    private val init = MediaFixtures.mp4Init(mp4)
    private val segs = MediaFixtures.mp4Segments(mp4)

    private fun source(): Pair<MseMediaSource, MseSourceBuffer> {
        val ms = MseMediaSource(1); ms.readyState = "open"
        return ms to ms.addBuffer(MediaType.parse("video/mp4; codecs=\"avc1.64001f, mp4a.40.2\"")!!)
    }
    private fun ranges(l: List<DoubleArray>) = l.map { "%.2f-%.2f".format(it[0], it[1]) }

    @Test fun anInitSegmentMakesTheTracksAndNoDataIsBufferedYet() {
        val (ms, sb) = source()
        var initFor: Double? = null; ms.onInit = { _, d -> initFor = d }
        sb.append(init)
        assertTrue(sb.initReceived); assertEquals(2, sb.trackBuffers().size)
        assertNotNull(ms.videoTrack()); assertNotNull(ms.audioTrack())
        assertTrue(sb.buffered().isEmpty()); assertTrue(ms.buffered().isEmpty())
        assertNotNull(initFor)
    }

    @Test fun appendedSegmentsGiveBufferedRanges() {
        val (ms, sb) = source(); sb.append(init)
        sb.append(segs[0])
        val r1 = ranges(ms.buffered()); assertEquals(1, r1.size); assertTrue(r1[0].startsWith("0.00-"), r1.toString())
        sb.append(segs[1])
        val r2 = ms.buffered(); assertEquals(1, r2.size, "the second fragment follows the first: one range")
        assertTrue(r2[0][1] > 1.9, ranges(r2).toString())
    }

    @Test fun aGapBetweenSegmentsMakesTwoRanges() {
        val (ms, sb) = source(); sb.append(init)
        sb.timestampOffsetUs = 0; sb.append(segs[0])
        sb.timestampOffsetUs = 5_000_000; sb.append(segs[1])
        val r = ms.buffered(); assertEquals(2, r.size, ranges(r).toString())
        assertTrue(r[1][0] > 5.9)
    }

    @Test fun removeDropsFramesAndTheDependentsUpToTheNextKeyFrame() {
        val (ms, sb) = source(); sb.append(init); sb.append(segs[0]); sb.append(segs[1])
        sb.remove(0, 500_000)   // the first key frame's group goes to the next key frame (at ~1.05 s)
        val r = ms.buffered(); assertEquals(1, r.size)
        assertTrue(r[0][0] >= 1.0, ranges(r).toString())
        sb.remove(0, Long.MAX_VALUE); assertTrue(ms.buffered().isEmpty()); assertEquals(0L, sb.bytes)
    }

    @Test fun appendingTheSameSegmentAgainReplacesItWithoutGrowing() {
        val (ms, sb) = source(); sb.append(init); sb.append(segs[0])
        val bytes = sb.bytes; val r = ranges(ms.buffered())
        sb.append(segs[0])
        assertEquals(bytes, sb.bytes); assertEquals(r, ranges(ms.buffered()))
    }

    @Test fun timestampOffsetShiftsTheFramesAndTheAppendWindowCutsThem() {
        val (ms, sb) = source(); sb.append(init)
        sb.timestampOffsetUs = 10_000_000; sb.append(segs[0])
        assertTrue(ms.buffered()[0][0] >= 10.0)
        val (ms2, sb2) = source(); sb2.append(init)
        sb2.appendWindowEndUs = 600_000; sb2.append(segs[0])
        assertTrue(ms2.buffered()[0][1] < 1.0, ranges(ms2.buffered()).toString())
    }

    @Test fun anEndedStreamReachesItsDuration() {
        val (ms, sb) = source(); sb.append(init); sb.append(segs[0]); sb.append(segs[1])
        ms.durationSec = 2.2; ms.setEnded(true)
        assertEquals(2.2, ms.buffered().last()[1])
    }

    @Test fun theQuotaDropsPlayedDataThenRefuses() {
        val (ms, sb) = source(); sb.append(init); sb.append(segs[0]); sb.append(segs[1])
        ms.playheadSec = { 100.0 }
        ms.reserve(1000)   // fits
        assertFailsWith<QuotaExceeded> { ms.reserve(MseMediaSource.QUOTA + 1) }
        // played data was dropped to make room
        assertTrue(ms.buffered().isEmpty(), "everything before the playhead's last 10 s is gone")
    }

    @Test fun badBytesAreADemuxErrorAndTheBufferKeepsWorking() {
        val (ms, sb) = source(); sb.append(init)
        assertFailsWith<DemuxError> { sb.append(ByteArray(64) { 0 }) }
        sb.append(segs[0]); assertEquals(1, ms.buffered().size)
    }

    @Test fun webmBuffers() {
        val ms = MseMediaSource(2); ms.readyState = "open"
        val sb = ms.addBuffer(MediaType.parse("video/webm; codecs=\"vp9, opus\"")!!)
        sb.append(MediaFixtures.bytes("av.webm"))
        assertEquals(2, sb.trackBuffers().size)
        val r = ms.buffered(); assertEquals(1, r.size); assertTrue(r[0][1] > 1.8, ranges(r).toString())
    }

    @Test fun bufferedIsTheIntersectionOfSeparateAudioAndVideoBuffers() {
        val ms = MseMediaSource(3); ms.readyState = "open"
        val a = ms.addBuffer(MediaType.parse("video/mp4")!!); val b = ms.addBuffer(MediaType.parse("video/mp4")!!)
        a.append(init); a.append(segs[0]); b.append(init)
        // b has tracks but no frames: nothing is playable
        assertTrue(ms.buffered().isEmpty())
        b.append(segs[0]); assertEquals(1, ms.buffered().size)
    }

    @Test fun canPlayTypeAnswersFromTheDevicesDecoders() {
        val fake = FakeMediaPlatform()
        val s = MediaSupport(fake)
        assertEquals("probably", s.canPlayType("video/mp4; codecs=\"avc1.64001f, mp4a.40.2\""))
        assertEquals("maybe", s.canPlayType("video/mp4"))
        assertEquals("", s.canPlayType("video/mp4; codecs=\"hvc1.1.6.L93.B0\""))   // no HEVC decoder on the fake
        assertEquals("maybe", s.canPlayType("audio/mpeg"))
        assertEquals("", s.canPlayType("video/x-flv")); assertEquals("", s.canPlayType("")); assertEquals("", s.canPlayType("not a type"))
        assertEquals("probably", s.canPlayType("video/webm; codecs=\"vp9, opus\""))
        assertEquals("", s.canPlayType("video/webm; codecs=\"vp8\""))
        fake.decoders.add("video/hevc"); assertEquals("probably", s.canPlayType("video/mp4; codecs=\"hvc1.1.6.L93.B0\""))
        assertEquals("", MediaSupport(null).canPlayType("video/mp4"))
    }

    @Test fun isTypeSupportedNeedsAContainerWeDemuxAndCodecsTheDeviceDecodes() {
        val s = MediaSupport(FakeMediaPlatform())
        assertTrue(s.isTypeSupported("video/mp4; codecs=\"avc1.4d401e\""))
        assertTrue(s.isTypeSupported("audio/mp4; codecs=\"mp4a.40.2\""))
        assertTrue(s.isTypeSupported("video/webm; codecs=\"vp9\""))
        assertTrue(s.isTypeSupported("audio/webm; codecs=\"opus\""))
        assertTrue(s.isTypeSupported("video/mp4"))
        assertFalse(s.isTypeSupported("video/mp4; codecs=\"av01.0.05M.08\""), "no AV1 decoder on the fake")
        assertFalse(s.isTypeSupported("video/webm; codecs=\"avc1.4d401e\""), "H.264 does not go in WebM")
        assertFalse(s.isTypeSupported("audio/mpeg")); assertFalse(s.isTypeSupported("video/ogg; codecs=\"theora\""))
        assertFalse(s.isTypeSupported("video/mp4; codecs=\"ec-3\"")); assertFalse(s.isTypeSupported("garbage"))
        assertFalse(MediaSupport(null).isTypeSupported("video/mp4"))
    }
}
