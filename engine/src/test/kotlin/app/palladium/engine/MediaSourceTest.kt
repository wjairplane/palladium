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
        assertFalse(s.isTypeSupported("video/mp4"), "Chromium wants codecs for MSE")
        assertFalse(s.isTypeSupported("video/mp4; codecs=\"av01.0.05M.08\""), "no AV1 decoder on the fake")
        assertFalse(s.isTypeSupported("video/webm; codecs=\"avc1.4d401e\""), "H.264 does not go in WebM")
        assertFalse(s.isTypeSupported("audio/mpeg")); assertFalse(s.isTypeSupported("video/ogg; codecs=\"theora\""))
        assertFalse(s.isTypeSupported("video/mp4; codecs=\"ec-3\"")); assertFalse(s.isTypeSupported("garbage"))
        assertFalse(MediaSupport(null).isTypeSupported("video/mp4"))
    }

    // The expected answers below were recorded from Chromium 153 (Playwright) for the codec strings, and from its source for what MSE ignores.
    @Test fun parametersChromiumIgnoresAreIgnoredAsItDoes() {
        val s = MediaSupport(FakeMediaPlatform())
        for (extra in listOf("width=99999", "height=99999", "framerate=9999", "bitrate=2000000000", "eotf=catavision", "decode-to-texture=nope", "cryptoblockformat=invalidformat", "tunnelmode=true", "experimental=invalid"))
            assertTrue(s.isTypeSupported("video/webm; codecs=\"vp9\"; $extra"), extra)
        assertTrue(s.isTypeSupported("audio/webm; codecs=\"opus\"; channels=99"))
        assertEquals("probably", s.canPlayType("video/webm; codecs=\"vp9\"; width=99999"))
    }

    @Test fun codecStringsAreValidatedLikeChromium() {
        val s = MediaSupport(FakeMediaPlatform().also { it.decoders.addAll(listOf("video/av01", "video/hevc", "video/x-vnd.on2.vp8")); it.specFilter = { true } })
        fun mse(c: String, c2: String = "video/webm") = s.isTypeSupported("$c2; codecs=\"$c\"")
        fun yes(c: String, c2: String = "video/webm") = assertTrue(mse(c, c2), "$c2 $c")
        fun no(c: String, c2: String = "video/webm") = assertFalse(mse(c, c2), "$c2 $c")
        // VP9: vp09.PP.LL.DD[.CC.cp.tc.mc[.FF]]
        yes("vp09.00.10.08"); yes("vp09.00.62.08"); yes("vp09.02.51.10.01.09.16.09.00"); yes("vp09.00.10.08.01.01.01.00.00")
        no("vp09.02.51.10.01.09.99.99.00"); no("vp09.00.99.08"); no("vp09.00.12.08"); no("vp09.00.63.08")
        no("vp09.04.10.08"); no("vp09.00.10.09"); no("vp09.00.10"); no("vp09.00.10.08.99")
        no("vp09.00.10.08.01.00.01.01.00"); no("vp09.00.10.08.01.13.01.01.00"); no("vp09.00.10.08.01.01.03.01.00")
        no("vp09.00.10.08.01.01.01.01.02"); no("vp09.00.10.08.04.01.01.01.00"); no("vp09.00.10.08.01.09.01.14.00")
        yes("vp9"); yes("vp8"); no("vp9.0"); no("VP9")
        // AV1: av01.P.LLT.DD[.M.CCC[.cp.tc.mc[.F]]]
        yes("av01.0.05M.08", "video/mp4"); yes("av01.0.31M.08", "video/mp4"); yes("av01.0.12H.08", "video/mp4"); yes("av01.0.05M.08.0.110.09.16.09.0", "video/mp4")
        no("av01.0.32M.08", "video/mp4"); no("av01.3.05M.08", "video/mp4"); no("av01.0.05M.09", "video/mp4"); no("av01.0.05X.08", "video/mp4")
        no("av01.0.5M.08", "video/mp4"); no("av01.0.05M", "video/mp4"); no("av99.0.05M.08", "video/mp4"); no("av01.0.05M.08.0.110.09.16.09.2", "video/mp4")
        no("av01.0.05M.08.0.110.99.16.09.0", "video/mp4")
        // H.264: avc1.PPCCLL, six hex digits, a profile_idc the standard has, reserved constraint bits zero
        for (c in listOf("avc1.42001E", "avc1.4D401F", "avc1.640C1F", "avc1.64001e", "avc1.42E01E", "avc1.58A01E", "avc1.6e001f", "avc3.42001E", "avc1.4200ff", "avc1.76001f")) assertTrue(mse(c, "video/mp4"), c)
        for (c in listOf("avc1.42FFFF", "avc1.123456", "avc1.42001", "avc1.2c001f", "avc1.8a001f", "avc1.4200 1E", "avc2.42001E", "avc1", "avc1.4d", "avc1.42001E.1")) assertFalse(mse(c, "video/mp4"), c)
        // audio
        yes("mp4a.40.2", "audio/mp4"); yes("mp4a.40.5", "audio/mp4"); yes("mp4a.40.29", "audio/mp4"); yes("mp4a.40.02", "audio/mp4"); yes("Opus", "audio/mp4")
        for (c in listOf("mp4a.40.99", "mp4a.40.1", "mp4a.40", "mp4a", "mp4a.41.2", "ec-3", "ac-3", "mp4v.20.9", "theora")) assertFalse(mse(c, "audio/mp4"), c)
        // the list itself
        assertTrue(s.isTypeSupported("video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"")); assertTrue(s.isTypeSupported("video/mp4;codecs=avc1.42001E")); assertTrue(s.isTypeSupported("VIDEO/MP4; CODECS=\"avc1.42001E\""))
        assertFalse(s.isTypeSupported("video/mp4; codecs='avc1.42001E'")); assertFalse(s.isTypeSupported("video/mp4; codecs=\"avc1.42001E,\"")); assertFalse(s.isTypeSupported("video/mp4; codecs=\"\""))
        assertFalse(s.isTypeSupported("video/mp4; codecs=\"avc1.42001E, nope\"")); assertFalse(s.isTypeSupported("video/mp4;")); assertFalse(s.isTypeSupported("video/webm"))
        assertFalse(s.isTypeSupported("video/webm; codecs=\"avc1.42001E\""), "H.264 does not go in WebM"); assertFalse(s.isTypeSupported("audio/webm; codecs=\"vp9\""), "a video codec in an audio container")
    }

    @Test fun codecsAreCheckedAgainstTheDevicesProfilesAndLevels() {
        val fake = FakeMediaPlatform(); val s = MediaSupport(fake)
        // the fake's default declaration: H.264 up to High 5.2, VP9 profiles 0 and 2 up to level 6.2, no AV1
        assertTrue(s.isTypeSupported("video/mp4; codecs=\"avc1.640033\"")); assertFalse(s.isTypeSupported("video/mp4; codecs=\"avc1.6e0033\""), "High 10 profile")
        assertTrue(s.isTypeSupported("video/mp4; codecs=\"avc1.640034\""), "level 5.2 is there")
        assertTrue(s.isTypeSupported("video/webm; codecs=\"vp09.02.51.10.01.09.16.09.00\"")); assertFalse(s.isTypeSupported("video/webm; codecs=\"vp09.01.10.08\""), "profile 1")
        fake.specFilter = { c -> if (c.family == "vp9") c.profile == 0 && c.level <= 41 else true }   // a modest decoder
        assertFalse(s.isTypeSupported("video/webm; codecs=\"vp09.02.51.10.01.09.16.09.00\""), "10-bit profile 2 without a decoder for it")
        assertFalse(s.isTypeSupported("video/webm; codecs=\"vp09.00.50.08\""), "level 5 above the decoder's 4.1"); assertTrue(s.isTypeSupported("video/webm; codecs=\"vp09.00.41.08\""))
        assertTrue(s.isTypeSupported("video/webm; codecs=\"vp9\""))
        // an unknown H.264 level is not refused by MSE, and canPlayType only says "maybe"
        assertTrue(s.isTypeSupported("video/mp4; codecs=\"avc1.4200ff\"")); assertEquals("maybe", s.canPlayType("video/mp4; codecs=\"avc1.4200ff\"")); assertEquals("probably", s.canPlayType("video/mp4; codecs=\"avc1.42001e\""))
        assertEquals("", s.canPlayType("video/mp4; codecs=\"avc1.42FFFF\""))
    }

    @Test fun decodingInfoChecksSizeRateAndHardware() {
        val fake = FakeMediaPlatform(); val s = MediaSupport(fake)
        val avc = "video/mp4; codecs=\"avc1.64001f\""
        assertTrue(s.decodingInfo(avc, true, 1920, 1080, 30.0, 4_000_000).let { it.supported && it.smooth && it.powerEfficient })
        assertFalse(s.decodingInfo(avc, true, 99999, 1080, 30.0, 0).supported); assertFalse(s.decodingInfo(avc, true, 1920, 1080, 9999.0, 0).supported)
        assertFalse(s.decodingInfo(avc, true, 7680, 4320, 30.0, 0).supported)
        fake.hardware = false; assertFalse(s.decodingInfo(avc, true, 1280, 720, 30.0, 0).powerEfficient); assertTrue(s.decodingInfo(avc, true, 1280, 720, 30.0, 0).supported)
        assertFalse(s.decodingInfo("video/webm; codecs=\"vp09.02.51.10.01.09.99.99.00\"", true, 1280, 720, 30.0, 0).supported)
        assertFalse(s.decodingInfo("video/mp4", true, 1280, 720, 30.0, 0).supported, "MSE needs codecs")
        assertTrue(s.decodingInfo("video/mp4; codecs=\"avc1.64001f\"", false, 1280, 720, 30.0, 0).supported)
        assertFalse(MediaSupport(null).decodingInfo(avc, true, 1280, 720, 30.0, 0).supported)
    }
}
