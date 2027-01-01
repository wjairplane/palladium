package app.palladium.engine

import app.palladium.engine.media.*
import kotlin.test.*

/** The element state machine against a fake platform and a manual clock: states, event order, autoplay policy, promises. */
class MediaStateTest {
    class Owner(var attrs: MutableMap<String, String> = HashMap(), var video: Boolean = true, var children: List<SourceRef> = emptyList(), var inDoc: Boolean = true) : MediaOwner {
        override val isVideo get() = video
        override fun attr(name: String) = attrs[name]
        override fun sources() = children
        override val connected get() = inDoc
    }

    class Env(val fake: FakeMediaPlatform) : MediaEnv {
        override val platform get() = fake
        override val support = MediaSupport(fake)
        var clock = 1000L
        val tasks = ArrayList<() -> Unit>()
        val timers = ArrayList<Pair<Long, () -> Unit>>()
        val events = ArrayList<String>()
        val logs = ArrayList<String>()
        var activated = false
        var opens = ArrayList<String>()
        val metadataOnlyOpens = ArrayList<Boolean>()
        var openResult: (String) -> OpenResult = { OpenResult(PlayerSource.Progressive(NullBytes, "video/mp4")) }
        var dispatchOpen: (() -> Unit) -> Unit = { it() }
        var repaints = 0
        override fun now() = clock
        override fun post(task: () -> Unit) { tasks.add(task) }
        override fun after(ms: Long, task: () -> Unit): () -> Unit { val t = clock + ms to task; timers.add(t); return { timers.remove(t) } }
        override fun fire(s: MediaElementState, type: String, target: Any?) { events.add(if (target != null) "$type@source" else type) }
        override fun log(line: String) { logs.add(line) }
        override fun repaint() { repaints++ }
        override fun userActivated() = activated
        override fun resolve(url: String) = if (url.startsWith("http")) url else "https://example.test/$url"
        override fun open(url: String, preloadMetadataOnly: Boolean, done: (OpenResult) -> Unit) {
            opens.add(url)
            metadataOnlyOpens.add(preloadMetadataOnly)
            dispatchOpen { done(openResult(url)) }
        }
        override fun mediaSourceFor(url: String): MseMediaSource? = null
        override fun playerChanged(s: MediaElementState, active: Boolean) {}
        fun run() { var guard = 0; while (tasks.isNotEmpty() && guard++ < 1000) tasks.removeAt(0)() }
        fun advance(ms: Long) { val end = clock + ms; while (true) { val next = timers.filter { it.first <= end }.minByOrNull { it.first } ?: break; timers.remove(next); clock = maxOf(clock, next.first); next.second(); run() }; clock = end; run() }
        fun take(): List<String> { val l = ArrayList(events); events.clear(); return l }
    }
    object NullBytes : ByteSource {
        override val size = 1000L; override val contentType = "video/mp4"
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int) = -1
        override fun cached() = emptyList<LongArray>()
        override fun close() {}
    }

    private val fake = FakeMediaPlatform()
    private val env = Env(fake)
    private fun state(owner: Owner = Owner(hashMapOf("src" to "clip.mp4"))) = MediaElementState(env, owner, "#1")
    private val info = MediaInfo(10.0, 320, 180, hasVideo = true, hasAudio = true, videoCodec = "avc1", audioCodec = "mp4a", decoder = "fake")
    private fun player() = fake.players.last()

    @Test fun firstFrameTimingUsesTheOutstandingPlayRequestAndResetsOnReuse() {
        val s = state(Owner(hashMapOf("src" to "clip.mp4", "preload" to "none")))
        val waiter = PlayWaiter({}, { _, _ -> })
        env.activated = true
        s.load(); env.run(); env.advance(5000)
        s.play(waiter); env.advance(90); s.play(waiter); env.advance(10)
        player().firstFrame()
        assertTrue(env.logs.any { "first frame after 5100 ms from load | play to first frame 100 ms" in it })
        s.releasePlayer("idle")
        env.advance(3000); s.play(waiter); env.advance(100); s.pause()
        env.advance(1000); s.play(waiter); env.advance(25); player().firstFrame()
        assertTrue("play to first frame 25 ms" in env.logs.last { "first frame after" in it })
    }

    @Test fun preloadedFrameHasNoInventedPlayLatency() {
        val s = state()
        env.activated = true
        s.play(PlayWaiter({}, { _, _ -> })); env.run()
        s.load(); env.run(); env.advance(200); player().firstFrame()
        s.play(PlayWaiter({}, { _, _ -> }))
        assertTrue("play to first frame preloaded" in env.logs.single { "first frame after" in it })
    }

    @Test fun aSourceStartsTheLoadAndTheEventsComeInTheOrderOfTheStandard() {
        val s = state(); s.load(); env.run()
        assertEquals(MediaElementState.NETWORK_LOADING, s.networkState)
        assertEquals(listOf("loadstart"), env.take())
        assertEquals("https://example.test/clip.mp4", s.currentSrc)
        player().metadata(info)
        assertEquals(listOf("durationchange", "loadedmetadata", "resize"), env.take())
        assertEquals(10.0, s.duration); assertEquals(320, s.videoWidth); assertEquals(MediaElementState.HAVE_METADATA, s.readyState)
        player().firstFrame()
        assertEquals(listOf("loadeddata"), env.take()); assertEquals(MediaElementState.HAVE_CURRENT_DATA, s.readyState)
        player().buffer(0.0, 1.0)
        assertEquals(listOf("canplay"), env.take().filter { it != "progress" }); assertEquals(MediaElementState.HAVE_FUTURE_DATA, s.readyState)
        player().buffer(0.0, 6.0)
        assertEquals(listOf("canplaythrough"), env.take().filter { it != "progress" }); assertEquals(MediaElementState.HAVE_ENOUGH_DATA, s.readyState)
    }

    @Test fun playResolvesWhenPlayingAndFiresPlayThenPlaying() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 8.0); env.take()
        var resolved = 0; var rejected = ""
        s.play(PlayWaiter({ resolved++ }, { n, _ -> rejected = n })); env.run()
        assertEquals(listOf("play", "playing"), env.take().filter { it == "play" || it == "playing" })
        assertEquals(1, resolved); assertEquals("", rejected)
        assertFalse(s.paused); assertTrue(player().playing)
    }

    @Test fun playBeforeDataFiresWaitingAndResolvesWhenThereIsEnough() {
        env.activated = true
        val s = state(); var resolved = 0
        s.load()
        s.play(PlayWaiter({ resolved++ }, { _, _ -> })); env.run()
        assertEquals(listOf("loadstart", "play", "waiting"), env.take())
        player().metadata(info); player().firstFrame(); env.take()
        assertEquals(0, resolved)
        player().buffer(0.0, 2.0); env.run()
        val ev = env.take(); assertTrue(ev.containsAll(listOf("canplay", "playing")), ev.toString())
        assertEquals(1, resolved)
    }

    @Test fun unmutedPlayWithoutAUserGestureIsRefusedMutedPlayIsAllowed() {
        val s = state(); var name = ""
        s.play(PlayWaiter({ name = "ok" }, { n, _ -> name = n })); env.run()
        assertEquals("NotAllowedError", name); assertTrue(s.paused)
        s.setMuted(true); name = ""
        s.play(PlayWaiter({ name = "ok" }, { n, _ -> name = n })); env.run()
        assertEquals("", name.takeIf { it == "NotAllowedError" } ?: ""); assertFalse(s.paused)
    }

    @Test fun anUnmutedPlayAfterATapIsAllowed() {
        var name = ""
        env.activated = true
        state().play(PlayWaiter({ name = "ok" }, { n, _ -> name = n })); env.run()
        assertNotEquals("NotAllowedError", name)
    }

    @Test fun mutedAutoplayStartsByItselfAndUnmutedAutoplayWaitsForAGesture() {
        val muted = state(Owner(hashMapOf("src" to "a.mp4", "autoplay" to "", "muted" to "")))
        muted.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 5.0); env.run()
        assertFalse(muted.paused); assertTrue(env.take().containsAll(listOf("play", "playing")))
        env.events.clear()
        val loud = MediaElementState(env, Owner(hashMapOf("src" to "b.mp4", "autoplay" to "")), "#2")
        loud.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 5.0); env.run()
        assertTrue(loud.paused); assertFalse(env.take().contains("play"))
    }

    @Test fun seekingFiresSeekingThenTimeupdateAndSeeked() {
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 9.0); env.take()
        player().autoSeeked = false
        s.setCurrentTime(4.0)
        assertTrue(s.seeking); assertEquals(4.0, s.currentTime)
        player().seekDone()
        assertEquals(listOf("seeking", "timeupdate", "seeked"), env.take().filter { it in setOf("seeking", "timeupdate", "seeked") })
        assertFalse(s.seeking); assertEquals(4.0, player().lastSeek)
    }

    @Test fun aSeekToAnUnbufferedPlaceWaitsForThePlayer() {
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 2.0); env.take()
        player().autoSeeked = false
        s.setCurrentTime(7.0)
        assertTrue(s.seeking); assertEquals(listOf("seeking"), env.take())
        player().buffer(6.0, 9.0); player().seekDone()
        assertFalse(s.seeking); assertTrue(env.take().containsAll(listOf("timeupdate", "seeked")))
    }

    @Test fun settingTheTimeBeforeMetadataIsTheStartPosition() {
        val s = state(); s.load(); s.setCurrentTime(3.0); assertEquals(3.0, s.currentTime)
        env.run(); player().metadata(info)
        assertEquals(3.0, player().lastSeek)
    }

    @Test fun theEndPausesAndFiresPauseThenEnded() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 10.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        player().reachEnd(); env.run()
        assertEquals(listOf("timeupdate", "pause", "ended"), env.take().filter { it in setOf("timeupdate", "pause", "ended") })
        assertTrue(s.ended); assertTrue(s.paused); assertEquals(10.0, s.currentTime)
    }

    @Test fun loopRestartsInsteadOfEnding() {
        env.activated = true
        val s = state(Owner(hashMapOf("src" to "a.mp4", "loop" to ""))); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 10.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        player().reachEnd(); env.run()
        assertFalse(s.ended); assertFalse(s.paused); assertEquals(0.0, player().lastSeek); assertFalse(env.take().contains("ended"))
    }

    @Test fun pauseFiresTimeupdateAndPauseAndRejectsPendingPlays() {
        env.activated = true
        val s = state(); var rej = ""
        s.play(PlayWaiter({}, { n, _ -> rej = n })); env.run(); env.take()
        s.pause(); env.run()
        assertEquals(listOf("timeupdate", "pause"), env.take()); assertEquals("AbortError", rej); assertTrue(s.paused)
    }

    @Test fun volumeMutedAndRateFireTheirEventsOnlyOnChange() {
        val s = state(); s.load(); env.run(); env.take()
        s.setVolume(1.0); s.setMuted(false); s.setPlaybackRate(1.0); assertTrue(env.take().isEmpty())
        s.setVolume(0.5); s.setMuted(true); s.setPlaybackRate(2.0)
        assertEquals(listOf("volumechange", "volumechange", "ratechange"), env.take())
        assertEquals(0.0, player().volumeSet); assertEquals(2.0, player().rateSet)
    }

    @Test fun startingStarvedAndResumingFiresWaitingThenPlaying() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 8.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        player().starve(true); env.run()
        assertEquals(listOf("waiting"), env.take()); assertEquals(MediaElementState.HAVE_CURRENT_DATA, s.readyState); assertEquals(1, player().stats.stalls)
        player().starve(false); env.run()
        assertTrue(env.take().contains("playing"))
    }

    @Test fun anUnsupportedSourceFiresErrorAndRejectsPlay() {
        env.activated = true
        env.openResult = { OpenResult(null, "no decoder", MediaErr.SRC_NOT_SUPPORTED) }
        val s = state(); var rej = ""
        s.play(PlayWaiter({}, { n, _ -> rej = n })); env.run()
        assertEquals("error", env.take().last()); assertEquals(MediaErr.SRC_NOT_SUPPORTED, s.errorCode)
        assertEquals("NotSupportedError", rej); assertEquals(MediaElementState.NETWORK_NO_SOURCE, s.networkState)
    }

    @Test fun sourceChildrenAreTriedInOrderSkippingTypesThePlatformCannotPlay() {
        fake.containers.remove("video/webm")
        val o = Owner(children = listOf(SourceRef("a.webm", "video/webm", "A"), SourceRef("b.mp4", "video/mp4; codecs=\"avc1.64001f\"", "B"), SourceRef("c.mp4", "video/mp4", "C")))
        val s = MediaElementState(env, o, "#1"); s.load(); env.run()
        assertEquals(listOf("loadstart", "error@source"), env.take()); assertEquals("https://example.test/b.mp4", s.currentSrc); assertEquals(listOf("https://example.test/b.mp4"), env.opens)
    }

    @Test fun aFailingSourceMovesOnToTheNextChild() {
        env.openResult = { u -> if (u.endsWith("a.mp4")) OpenResult(null, "HTTP 404") else OpenResult(PlayerSource.Progressive(NullBytes, "video/mp4")) }
        val o = Owner(children = listOf(SourceRef("a.mp4", null, "A"), SourceRef("b.mp4", null, "B")))
        val s = MediaElementState(env, o, "#1"); s.load(); env.run()
        assertEquals(listOf("https://example.test/a.mp4", "https://example.test/b.mp4"), env.opens)
        assertTrue(env.take().contains("error@source")); assertEquals("https://example.test/b.mp4", s.currentSrc)
    }

    @Test fun anEmptySrcFailsWithoutFetchingAnything() {
        env.activated = true
        val s = state(Owner(hashMapOf("src" to ""))); s.load(); env.run()
        assertTrue(env.opens.isEmpty(), "nothing is fetched for src=\"\": ${env.opens}")
        assertEquals(listOf("loadstart", "error"), env.take()); assertEquals(MediaErr.SRC_NOT_SUPPORTED, s.errorCode)
        assertEquals(MediaElementState.NETWORK_NO_SOURCE, s.networkState)
    }

    @Test fun noSrcAndNoSourceMeansNoLoadAtAll() {
        val s = state(Owner()); s.load(); env.run()
        assertTrue(env.take().isEmpty()); assertEquals(MediaElementState.NETWORK_EMPTY, s.networkState); assertTrue(env.opens.isEmpty())
    }

    @Test fun preloadNoneWaitsForPlay() {
        env.activated = true
        val s = state(Owner(hashMapOf("src" to "a.mp4", "preload" to "none"))); s.load(); env.run()
        assertTrue(env.opens.isEmpty()); assertEquals(MediaElementState.NETWORK_IDLE, s.networkState); assertEquals(listOf("loadstart", "suspend"), env.take())
        s.play(PlayWaiter({}, { _, _ -> })); env.run()
        assertEquals(listOf(false), env.metadataOnlyOpens)
    }

    @Test fun playingPromotesMetadataPreloadWhetherOrNotTheOpenHasFinished() {
        for (stillOpening in listOf(false, true)) {
            val env = Env(FakeMediaPlatform())
            env.activated = true
            var completeOpen: (() -> Unit)? = null
            if (stillOpening) env.dispatchOpen = { completeOpen = it }
            val prefetches = ArrayList<Pair<Long, Long>>()
            val bytes = object : ByteSource by NullBytes {
                override fun prefetch(pos: Long, bytes: Long) { prefetches.add(pos to bytes) }
            }
            env.openResult = { OpenResult(PlayerSource.Progressive(bytes, "video/mp4")) }
            val s = MediaElementState(env, Owner(hashMapOf("src" to "a.mp4", "preload" to "metadata")), "#1")
            val waiter = PlayWaiter({}, { _, _ -> })
            s.load(); env.run()
            assertEquals(listOf(true), env.metadataOnlyOpens)
            assertTrue(prefetches.isEmpty())

            s.play(waiter); env.run()
            completeOpen?.invoke()
            assertEquals(listOf(0L to PLAYBACK_PREFETCH_BYTES), prefetches)
            assertTrue(env.fake.players.single().playing)

            s.pause(); s.play(waiter); env.run()
            assertEquals(1, prefetches.size)
            assertEquals(1, env.opens.size)
        }
    }

    @Test fun loadAgainAbortsAndEmptiesAndRestarts() {
        val s = state(); s.load(); env.run(); player().metadata(info); env.take()
        s.load(); env.run()
        val ev = env.take()
        assertEquals(listOf("abort", "emptied", "durationchange", "loadstart"), ev)
        assertTrue(fake.players.first().released); assertEquals(MediaElementState.HAVE_NOTHING, s.readyState); assertTrue(s.duration.isNaN())
    }

    @Test fun releaseFreesThePlayerAndRejectsWaitingPlays() {
        env.activated = true
        val s = state(); var rej = ""
        s.play(PlayWaiter({}, { n, _ -> rej = n })); env.run(); player().metadata(info)
        s.release("test"); env.run()
        assertTrue(player().released); assertEquals("AbortError", rej)
        assertTrue(env.logs.any { it.startsWith("media: #1 release (test)") && "decoder fake" in it && "stalls 0" in it && "dropped 0" in it }, env.logs.toString())
    }

    @Test fun anElementLeftOutOfTheDocumentIsPausedThenItsPlayerIsGivenBack() {
        env.activated = true
        val o = Owner(hashMapOf("src" to "a.mp4")); val s = MediaElementState(env, o, "#1"); s.load(); env.run()
        player().metadata(info); player().firstFrame(); player().buffer(0.0, 8.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        o.inDoc = false
        env.advance(300); assertTrue(s.paused); assertFalse(player().released)
        env.advance(5500); assertTrue(player().released)
    }

    @Test fun playedTimeRangesFollowPlayAndPause() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 9.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run()
        player().pos = 2.5
        s.pause()
        val r = s.played(); assertEquals(1, r.size); assertEquals(0.0, r[0][0]); assertEquals(2.5, r[0][1])
    }

    @Test fun backgroundPausesPlaybackWithAPauseEvent() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 9.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        s.pauseForBackground(); env.run()
        assertTrue(s.paused); assertTrue(env.take().contains("pause"))
    }

    @Test fun tickFiresTimeupdateWhilePlayingAboutEveryQuarterSecond() {
        env.activated = true
        val s = state(); s.load(); env.run(); player().metadata(info); player().firstFrame(); player().buffer(0.0, 9.0)
        s.play(PlayWaiter({}, { _, _ -> })); env.run(); env.take()
        for (i in 1..4) { player().pos = i * 0.25; env.advance(250) }
        assertEquals(4, env.take().count { it == "timeupdate" })
    }
}
