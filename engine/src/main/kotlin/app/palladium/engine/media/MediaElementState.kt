package app.palladium.engine.media

/** A `<source>` child of a media element. */
class SourceRef(val src: String?, val type: String?, val token: Any?)

/** The element a [MediaElementState] belongs to, as the state machine sees it. */
interface MediaOwner {
    val isVideo: Boolean
    fun attr(name: String): String?
    fun sources(): List<SourceRef>
    val connected: Boolean
}

/** What a [PlayerSource] open produced: a source, or why not. */
class OpenResult(val source: PlayerSource?, val error: String? = null, val code: Int = MediaErr.SRC_NOT_SUPPORTED)

/** The page services a media element needs; the manager implements them for a real page, tests with a manual clock. */
interface MediaEnv {
    val platform: MediaPlatform
    val support: MediaSupport
    fun now(): Long
    /** Runs [task] on the event thread, after the tasks queued before it. */
    fun post(task: () -> Unit)
    /** Runs [task] after [ms] on a timer thread (not the event thread); the result cancels it. */
    fun after(ms: Long, task: () -> Unit): () -> Unit
    /** Fires event [type] at the element ([target] null) or at the `<source>` element [target]; always asynchronous, in order. */
    fun fire(s: MediaElementState, type: String, target: Any? = null)
    fun log(line: String)
    /** The element's picture or controls changed: draw again. */
    fun repaint()
    /** The element's size changed (its video's size became known): lay the page out again. */
    fun relayout() {}
    /** True once the user has tapped or typed in this page (Chrome's "sticky activation"). */
    fun userActivated(): Boolean
    fun resolve(url: String): String
    /** Opens [url] (off the calling thread); [done] is called once, from any thread. */
    fun open(url: String, preloadMetadataOnly: Boolean, done: (OpenResult) -> Unit)
    /** A MediaSource made by `URL.createObjectURL`, or null for any other URL. */
    fun mediaSourceFor(url: String): MseMediaSource?
    /** Called when this element has a player now (true) or gave it up (false): the page keeps a few decoders at most. */
    fun playerChanged(s: MediaElementState, active: Boolean)
}

/** A play() call waiting for the element to play. */
class PlayWaiter(val resolve: () -> Unit, val reject: (name: String, message: String) -> Unit)

/**
 * The state of one `<video>` or `<audio>` element: network and ready state, position, volume, the events in the order the HTML standard
 * gives them, the promises of `play()`, the autoplay policy and the player the platform makes for it. No JS in here: the bindings read these
 * members and [MediaEnv.fire] turns the event names into DOM events. Every member may be called from any thread (one lock).
 */
class MediaElementState(val env: MediaEnv, val owner: MediaOwner, val label: String) {
    // ---- the standard's members
    var networkState = NETWORK_EMPTY; private set
    var readyState = HAVE_NOTHING; private set
    var paused = true; private set
    var seeking = false; private set
    var duration = Double.NaN; private set
    var videoWidth = 0; private set
    var videoHeight = 0; private set
    var currentSrc = ""; private set
    var errorCode = 0; private set
    var errorMessage = ""; private set
    var volume = 1.0; private set
    var muted: Boolean = owner.attr("muted") != null; private set
    var playbackRate = 1.0; private set
    var defaultPlaybackRate = 1.0; private set
    var hasAudio: Boolean? = null; private set
    var hasVideo: Boolean? = null; private set

    private var player: MediaPlayer? = null
    private var metadataPreload: ByteSource? = null
    private var generation = 0
    private var pos = 0.0
    private var seekTarget = 0.0
    private var defaultStart = -1.0
    private var endedFlag = false
    private var haveFrame = false
    private var starved = false
    private var autoplayPending = true
    private var released = false
    private var lastBufferedEnd = -1.0
    private var cancelTick: (() -> Unit)? = null
    private var lastTickPos = -1.0
    private var loadStartMs = 0L
    private var playRequestedAt: Long? = null
    private var playToFrame = "pending"
    private var candidates: List<SourceRef> = emptyList()
    private var candidateIndex = 0
    private var attemptedSrcAttr = false
    private var metadataReady = false
    private var info: MediaInfo? = null
    private val waiters = ArrayList<PlayWaiter>()
    private val playedRanges = ArrayList<DoubleArray>()
    private var playedFrom = -1.0
    private var lastStats = ""
    @Volatile private var frameCache: VideoFrame? = null
    /** Set by the manager when the element is no longer in the document. */
    var detachedSince = 0L

    val ended: Boolean get() = synchronized(this) { endedFlag && readyState >= HAVE_METADATA && !loop }
    val loop: Boolean get() = owner.attr("loop") != null
    val autoplay: Boolean get() = owner.attr("autoplay") != null
    val preload: String get() = when (owner.attr("preload")?.lowercase()) { "none" -> "none"; "metadata" -> "metadata"; "auto", "" -> "auto"; else -> if (owner.isVideo) "metadata" else "auto" }
    val hasPlayer: Boolean get() = player != null
    val stats: PlayerStats? get() = player?.stats

    // ------------------------------------------------------------------ loading
    /** The element's `load()`: abort what is going on and start the resource selection again. */
    fun load() = synchronized(this) { startLoad("load()") }

    /** `src` changed or a `<source>` appeared: the standard's "if the element has no src attribute and gets a source child" and the src setter's load. */
    fun sourceChanged(fromSourceChild: Boolean) = synchronized(this) {
        if (fromSourceChild) { if (networkState != NETWORK_EMPTY && networkState != NETWORK_NO_SOURCE) return; if (owner.attr("src") != null) return }
        startLoad(if (fromSourceChild) "source added" else "src changed")
    }

    private fun startLoad(why: String, requestTime: Long? = null) {
        if (released) return
        generation++
        val g = generation
        val hadPlayer = player != null
        dropPlayer("load ($why)")
        playRequestedAt = requestTime
        playToFrame = "pending"
        if (networkState == NETWORK_LOADING || networkState == NETWORK_IDLE) fire("abort")
        if (networkState != NETWORK_EMPTY) {
            fire("emptied")
            readyState = HAVE_NOTHING; haveFrame = false; metadataReady = false
            if (!paused) { paused = true; rejectWaiters("AbortError", "The play() request was interrupted by a new load request.") }
            seeking = false
            if (!duration.isNaN()) { duration = Double.NaN; fire("durationchange") }
        }
        pos = 0.0; defaultStart = -1.0; endedFlag = false; starved = false
        playedRanges.clear(); playedFrom = -1.0; lastBufferedEnd = -1.0
        errorCode = 0; errorMessage = ""; currentSrc = ""; videoWidth = 0; videoHeight = 0; info = null; frameCache = null
        playbackRate = defaultPlaybackRate; autoplayPending = true
        networkState = NETWORK_NO_SOURCE
        // the resource selection: which sources there are is decided now, the work (and the failures) run as a task after the script that changed the source
        val src = owner.attr("src")
        // an empty src attribute is an error (MEDIA_ERR_SRC_NOT_SUPPORTED) and fetches nothing: resolved against the page it would be the page itself (BBC sets it after a probe)
        candidates = if (src != null) (if (src.isBlank()) emptyList() else listOf(SourceRef(src, null, null))) else owner.sources().filter { !it.src.isNullOrBlank() }
        candidateIndex = 0; attemptedSrcAttr = src != null
        if (candidates.isEmpty() && src == null) { networkState = NETWORK_EMPTY; return }
        networkState = NETWORK_LOADING
        loadStartMs = env.now()
        fire("loadstart")
        env.post { synchronized(this) { if (generation == g && !released) { if (candidates.isEmpty()) failAll(g) else tryCandidate(g) } } }
        if (hadPlayer) env.repaint()
    }

    private fun failAll(g: Int) {
        errorCode = MediaErr.SRC_NOT_SUPPORTED; errorMessage = "MEDIA_ELEMENT_ERROR: Format error"
        networkState = NETWORK_NO_SOURCE
        fire("error")
        rejectWaiters("NotSupportedError", "Failed to load because no supported source was found.")
    }

    private fun tryCandidate(g: Int, force: Boolean = false) {
        while (candidateIndex < candidates.size) {
            val c = candidates[candidateIndex]
            val url = env.resolve(c.src!!.trim())
            if (c.type != null && c.type.isNotBlank() && env.support.canPlayType(c.type).isEmpty()) { sourceFailed(c, "type ${c.type} not supported"); candidateIndex++; continue }
            if (url.isEmpty()) { sourceFailed(c, "empty url"); candidateIndex++; continue }
            currentSrc = url
            val metadataOnly = !force && preload != "auto" && !autoplay && paused
            if (!force && preload == "none" && paused && !autoplay) {
                // nothing is fetched until play() (or load()): the element idles with its source chosen
                networkState = NETWORK_IDLE; fire("suspend"); deferred = true; return
            }
            deferred = false
            env.log("media: $label open ${shortUrl(url)} (${if (owner.isVideo) "video" else "audio"})")
            env.open(url, metadataOnly) { r -> synchronized(this) { if (generation == g && !released) opened(g, r, c, metadataOnly) else (r.source as? PlayerSource.Progressive)?.bytes?.close() } }
            return
        }
        // out of candidates
        if (attemptedSrcAttr || candidates.isNotEmpty()) failAll(g)
    }
    private var deferred = false
    private var mse: MseMediaSource? = null
    private val mseListener: () -> Unit = { env.post { synchronized(this) { if (!released) refreshFromMse() } } }

    /** MediaSource data or duration changed: the element's duration, progress and readiness follow. */
    private fun refreshFromMse() {
        val ms = mse ?: return
        if (player == null) return
        val d = ms.durationSec
        if (metadataReady && !d.isNaN() && d != duration) { duration = d; fire("durationchange"); if (currentTime > d && d.isFinite()) seekInternal(d) }
        evaluate(); checkProgress()
    }

    private fun sourceFailed(c: SourceRef, why: String) {
        env.log("media: $label source ${shortUrl(c.src ?: "")} skipped: $why")
        if (!attemptedSrcAttr) fire("error", c.token)
    }

    private fun opened(g: Int, r: OpenResult, c: SourceRef, metadataOnly: Boolean) {
        val s = r.source
        if (s == null) {
            env.log("media: $label open failed: ${r.error}")
            if (r.code == MediaErr.NETWORK) { errorCode = MediaErr.NETWORK; errorMessage = r.error ?: "MEDIA_ELEMENT_ERROR: Network error"; networkState = NETWORK_IDLE; fire("error"); rejectWaiters("NotSupportedError", "The media resource could not be loaded."); return }
            sourceFailed(c, r.error ?: "could not be opened"); candidateIndex++; tryCandidate(g); return
        }
        env.playerChanged(this, true)
        val p = try { env.platform.create(s, ListenerOf(g), label) } catch (e: Throwable) { env.log("media: $label player failed: $e"); sourceFailed(c, "no player: ${e.message}"); candidateIndex++; env.playerChanged(this, false); tryCandidate(g); return }
        player = p
        if (metadataOnly && s is PlayerSource.Progressive) metadataPreload = s.bytes
        (s as? PlayerSource.Stream)?.let { st -> (st.source as? MseMediaSource)?.let { ms -> mse = ms; ms.playheadSec = { currentTime }; ms.addListener(mseListener) } }
        p.setVolume(if (muted) 0.0 else volume); p.setRate(playbackRate)
        if (!paused) startPlayback()
        ensureTicking()
    }

    private fun startPlayback() {
        val p = player ?: return
        metadataPreload?.prefetch(0, PLAYBACK_PREFETCH_BYTES)
        metadataPreload = null
        p.play()
    }

    /** Forwards one player's callbacks, ignoring those of a player the element has given up. */
    private inner class ListenerOf(val g: Int) : PlayerListener {
        private inline fun ok(f: () -> Unit) { synchronized(this@MediaElementState) { if (generation == g && !released) f() } }
        override fun metadata(info: MediaInfo) = ok { onMetadata(info) }
        override fun firstFrame() = ok { onFirstFrame() }
        override fun waiting(starved: Boolean) = ok { onWaiting(starved) }
        override fun ended() = ok { onEnded() }
        override fun seeked() = ok { onSeeked() }
        override fun error(code: Int, message: String) = ok { onError(code, message) }
        override fun frame() { if (generation == g && !released) { frameCache = player?.frame; env.repaint() } }
        override fun progress() = ok { onProgress() }
        override fun pausedByPlatform(reason: String) = ok { if (!paused) { pause(); env.log("media: $label paused ($reason)") } }
    }

    // ------------------------------------------------------------------ what the player reports (already filtered by generation)
    fun onMetadata(info: MediaInfo) {
        this.info = info
        metadataReady = true
        hasAudio = info.hasAudio; hasVideo = info.hasVideo
        val sizeChanged = videoWidth != info.width || videoHeight != info.height
        videoWidth = info.width; videoHeight = info.height
        val d = info.durationSec
        val old = duration
        duration = if (d.isNaN() || d < 0) Double.POSITIVE_INFINITY else d
        readyState = HAVE_METADATA
        if (old.isNaN() || old != duration) fire("durationchange")
        fire("loadedmetadata")
        if (owner.isVideo && info.width > 0 && info.height > 0) fire("resize")
        env.log("media: $label metadata: ${info.videoCodec.ifEmpty { "-" }} / ${info.audioCodec.ifEmpty { "-" }} ${info.width}x${info.height} duration ${if (duration.isInfinite()) "unknown" else "%.2f".format(duration)} s, decoder ${info.decoder.ifEmpty { "?" }}")
        if (defaultStart > 0) { val t = defaultStart; defaultStart = -1.0; seekInternal(t) }
        if (sizeChanged && owner.isVideo) env.relayout() else env.repaint()
    }

    fun onFirstFrame() {
        if (haveFrame) return
        haveFrame = true
        if (readyState < HAVE_CURRENT_DATA) readyState = HAVE_CURRENT_DATA
        val now = env.now()
        val ms = now - loadStartMs
        playToFrame = playRequestedAt?.let { "${now - it} ms" } ?: "preloaded"
        player?.stats?.firstFrameMs = ms
        fire("loadeddata")
        env.log("media: $label first frame after $ms ms from load | play to first frame $playToFrame (${player?.stats?.codec ?: ""} ${player?.stats?.decoder ?: ""})" + (player?.stats?.io?.invoke()?.let { if (it.isEmpty()) "" else " | $it" } ?: ""))
        frameCache = player?.frame
        evaluate()
        env.repaint()
    }

    fun onWaiting(starved: Boolean) {
        if (this.starved == starved) return
        this.starved = starved
        if (starved) player?.stats?.let { it.stalls++ }
        evaluate()
    }

    fun onProgress() { evaluate(); checkProgress() }

    fun onSeeked() {
        if (!seeking) return
        seeking = false
        pos = player?.position ?: seekTarget
        endedFlag = false
        fire("timeupdate"); fire("seeked")
        evaluate()
        env.repaint()
    }

    fun onEnded() {
        if (loop) { seekInternal(0.0); return }
        pos = if (duration.isFinite()) duration else pos
        endedFlag = true
        fire("timeupdate")
        if (!paused) { paused = true; closePlayedRange(); fire("pause") }
        fire("ended")
        evaluate()
    }

    fun onError(code: Int, message: String) {
        env.log("media: $label error $code: $message")
        // a source that fails before its metadata with others still to try moves on
        if (!metadataReady && candidateIndex + 1 < candidates.size) {
            val c = candidates[candidateIndex]
            dropPlayer("error: $message"); sourceFailed(c, message); candidateIndex++; tryCandidate(generation); return
        }
        errorCode = code; errorMessage = "MEDIA_ELEMENT_ERROR: $message"
        if (!metadataReady) networkState = NETWORK_NO_SOURCE else networkState = NETWORK_IDLE
        fire("error")
        if (!paused) { paused = true; closePlayedRange() }
        rejectWaiters(if (code == MediaErr.SRC_NOT_SUPPORTED) "NotSupportedError" else "AbortError", "The media resource could not be played: $message")
        dropPlayer("error")
    }

    // ------------------------------------------------------------------ the page's calls
    /** The `currentTime` getter. */
    val currentTime: Double get() = synchronized(this) {
        val p = player
        when {
            seeking -> seekTarget
            endedFlag && duration.isFinite() -> duration
            p != null && readyState >= HAVE_METADATA -> { val v = p.position; if (v.isNaN()) pos else v.coerceIn(0.0, if (duration.isFinite()) duration else v) }
            defaultStart >= 0 -> defaultStart
            else -> pos
        }
    }

    fun setCurrentTime(t: Double) = synchronized(this) {
        if (readyState == HAVE_NOTHING) { defaultStart = maxOf(0.0, t); pos = defaultStart; return@synchronized }
        seekInternal(t)
    }

    private fun seekInternal(t0: Double) {
        var t = if (t0.isNaN()) 0.0 else t0
        if (t < 0) t = 0.0
        if (duration.isFinite() && t > duration) t = duration
        val p = player
        seeking = true; seekTarget = t; endedFlag = false
        closePlayedRange()
        fire("seeking")
        if (p == null) { seeking = false; pos = t; env.post { synchronized(this) { fire("timeupdate"); fire("seeked") } }; return }
        p.seek(t)
        ensureTicking()
    }

    fun play(w: PlayWaiter) = synchronized(this) {
        if (released) { env.post { w.reject("AbortError", "The element was removed.") }; return@synchronized }
        // the autoplay policy: sound needs a user gesture (muted video may start by itself)
        val silent = muted || volume == 0.0 || hasAudio == false
        env.log("media: $label play() muted=$muted volume=$volume hasAudio=$hasAudio activated=${env.userActivated()} readyState=$readyState network=$networkState")
        if (!silent && !env.userActivated()) { env.post { w.reject("NotAllowedError", "play() failed because the user didn't interact with the document first.") }; return@synchronized }
        if (errorCode == MediaErr.SRC_NOT_SUPPORTED || (networkState == NETWORK_NO_SOURCE && owner.attr("src") == null && owner.sources().isEmpty())) {
            env.post { w.reject("NotSupportedError", if (errorCode != 0) "Failed to load because no supported source was found." else "The element has no supported sources.") }; return@synchronized
        }
        // Start before opening a deferred resource. A decoder may deliver a frame
        // synchronously. Multiple pending play() calls share the original request.
        if (networkState == NETWORK_EMPTY) startLoad("play()", env.now())
        else if (paused && !haveFrame) playRequestedAt = env.now()
        if (deferred) { deferred = false; networkState = NETWORK_LOADING; tryCandidate(generation, force = true) }
        if (paused) {
            paused = false
            if (endedFlag && duration.isFinite()) { endedFlag = false; seekInternal(0.0) }
            autoplayPending = false
            playedFrom = currentTime
            fire("play")
            startPlayback()
            if (readyState >= HAVE_FUTURE_DATA && !starved) { fire("playing"); env.post { w.resolve() } } else { fire("waiting"); waiters.add(w) }
            ensureTicking()
        } else {
            if (readyState >= HAVE_FUTURE_DATA) env.post { w.resolve() } else waiters.add(w)
        }
    }

    fun pause() = synchronized(this) {
        if (!paused) {
            paused = true; autoplayPending = false; playRequestedAt = null
            closePlayedRange()
            player?.pause()
            fire("timeupdate"); fire("pause")
            rejectWaiters("AbortError", "The play() request was interrupted by a call to pause().")
        }
    }

    fun setVolume(v: Double) = synchronized(this) { if (v != volume) { volume = v; applyVolume(); fire("volumechange") } }
    fun setMuted(m: Boolean) = synchronized(this) { if (m != muted) { muted = m; applyVolume(); fire("volumechange") } }
    private fun applyVolume() { player?.setVolume(if (muted) 0.0 else volume) }
    fun setPlaybackRate(r: Double) = synchronized(this) { if (r != playbackRate) { playbackRate = r; player?.setRate(r); fire("ratechange") } }
    fun setDefaultPlaybackRate(r: Double) = synchronized(this) { if (r != defaultPlaybackRate) { defaultPlaybackRate = r; fire("ratechange") } }

    /** The ranges the page can seek to. */
    fun seekable(): List<DoubleArray> = synchronized(this) { if (readyState == HAVE_NOTHING || duration.isNaN()) emptyList() else listOf(doubleArrayOf(0.0, if (duration.isFinite()) duration else maxOf(currentTime, buffered().lastOrNull()?.get(1) ?: 0.0))) }
    fun buffered(): List<DoubleArray> = synchronized(this) { player?.buffered() ?: emptyList() }
    fun played(): List<DoubleArray> = synchronized(this) {
        val l = ArrayList(playedRanges)
        if (!paused && playedFrom >= 0) l.add(doubleArrayOf(playedFrom, maxOf(playedFrom, currentTime)))
        l
    }
    private fun closePlayedRange() {
        if (playedFrom >= 0) { val e = currentTimeUnlocked(); if (e > playedFrom) playedRanges.add(doubleArrayOf(playedFrom, e)); playedFrom = -1.0 }
        if (!paused) playedFrom = -1.0
    }
    private fun currentTimeUnlocked(): Double = player?.position?.takeIf { !it.isNaN() } ?: pos

    /** The newest picture to draw, or null (the poster shows). */
    fun frame(): VideoFrame? = frameCache

    // ------------------------------------------------------------------ readiness, ticks
    private fun evaluate() {
        val p = player ?: return
        if (!haveFrame || readyState == HAVE_NOTHING) return
        val cur = if (seeking) seekTarget else (p.position.takeIf { !it.isNaN() } ?: pos)
        val buf = p.buffered()
        var ahead = 0.0; var last = 0.0
        for (r in buf) { if (cur >= r[0] - 0.1 && cur <= r[1] + 0.001) ahead = r[1] - cur; last = maxOf(last, r[1]) }
        val complete = duration.isFinite() && last >= duration - 0.05
        val dueToEnd = duration.isFinite() && cur >= duration - 0.05
        val want = when {
            seeking && ahead <= 0.0 -> HAVE_CURRENT_DATA
            starved -> HAVE_CURRENT_DATA
            endedFlag || complete && ahead > 0.0 || ahead >= 3.0 || dueToEnd -> HAVE_ENOUGH_DATA
            ahead > 0.0 -> HAVE_FUTURE_DATA
            else -> HAVE_CURRENT_DATA
        }
        val old = readyState
        if (want == old) return
        readyState = want
        if (old < HAVE_FUTURE_DATA && want >= HAVE_FUTURE_DATA) {
            fire("canplay")
            if (!paused) { fire("playing"); resolveWaiters() } else maybeAutoplay()
        }
        if (old < HAVE_ENOUGH_DATA && want == HAVE_ENOUGH_DATA) { fire("canplaythrough"); if (readyState >= HAVE_FUTURE_DATA && !paused) resolveWaiters() }
        if (old >= HAVE_FUTURE_DATA && want < HAVE_FUTURE_DATA && !paused && !endedFlag) fire("waiting")
    }

    private fun maybeAutoplay() {
        if (!autoplayPending || !paused || owner.attr("autoplay") == null) return
        autoplayPending = false
        val silent = muted || volume == 0.0 || hasAudio == false
        if (!silent && !env.userActivated()) { env.log("media: $label autoplay blocked (sound without a user gesture)"); return }
        paused = false; playedFrom = currentTimeUnlocked()
        fire("play"); startPlayback(); fire("playing")
    }

    private fun checkProgress() {
        val b = player?.buffered() ?: return
        val end = b.maxOfOrNull { it[1] } ?: 0.0
        if (end != lastBufferedEnd) {
            lastBufferedEnd = end
            fire("progress")
            if (networkState == NETWORK_LOADING && duration.isFinite() && end >= duration - 0.05) { networkState = NETWORK_IDLE; fire("suspend") }
        }
    }

    private fun ensureTicking() {
        if (cancelTick != null || released) return
        val g = generation
        cancelTick = env.after(TICK_MS) { synchronized(this) { cancelTick = null; if (!released) tick(g) } }
    }

    private fun tick(g: Int) {
        val p = player ?: return
        evaluate(); checkProgress()
        if (!paused && !seeking) {
            val t = p.position
            if (t != lastTickPos) { lastTickPos = t; fire("timeupdate") }
        }
        // a player of an element that left the document is let go after a while
        if (!owner.connected) { if (detachedSince == 0L) { detachedSince = env.now(); if (!paused) pauseSilently() } else if (env.now() - detachedSince > DETACH_RELEASE_MS) { releasePlayer("removed from the document"); return } } else detachedSince = 0L
        val s = p.stats
        if (s.decoded + s.dropped != 0 && "${s.dropped}/${s.stalls}" != lastStats) { lastStats = "${s.dropped}/${s.stalls}" }
        ensureTicking()
    }

    private fun pauseSilently() { paused = true; playRequestedAt = null; closePlayedRange(); player?.pause(); fire("timeupdate"); fire("pause"); rejectWaiters("AbortError", "The element was removed.") }

    // ------------------------------------------------------------------ resolving promises, events
    private fun resolveWaiters() { val l = ArrayList(waiters); waiters.clear(); for (w in l) env.post { w.resolve() } }
    private fun rejectWaiters(name: String, msg: String) { val l = ArrayList(waiters); waiters.clear(); for (w in l) env.post { w.reject(name, msg) } }
    private fun fire(type: String, target: Any? = null) { env.fire(this, type, target) }

    // ------------------------------------------------------------------ the app's calls
    /** The app went to the background: sound stops (the page sees a `pause`, as when a call comes in). */
    fun pauseForBackground() = synchronized(this) { if (!paused) { pause(); env.log("media: $label paused (app in the background)") } }

    /** Pointer on the controls drew the element again. */
    fun togglePlay() { if (paused) play(PlayWaiter({}, { _, _ -> })) else pause() }

    // ------------------------------------------------------------------ release
    private fun dropPlayer(why: String) {
        val p = player ?: return
        player = null
        metadataPreload = null
        mse?.removeListener(mseListener); mse = null
        val s = p.stats
        env.log("media: $label release ($why) | ${shortUrl(currentSrc)} | codec ${s.codec.ifEmpty { "?" }} | decoder ${s.decoder.ifEmpty { "?" }} | first frame ${if (s.firstFrameMs >= 0) "${s.firstFrameMs} ms" else "never"} | play to first frame ${if (haveFrame) playToFrame else "never"} | decoded ${s.decoded} | stalls ${s.stalls} | dropped ${s.dropped}" + s.io().let { if (it.isEmpty()) "" else " | $it" })
        try { p.release() } catch (e: Throwable) { env.log("media: $label release failed: $e") }
        frameCache = null
        cancelTick?.invoke(); cancelTick = null
        env.playerChanged(this, false)
    }

    /** Gives the decoders back but keeps the element (it plays again from `load()`). */
    fun releasePlayer(why: String) = synchronized(this) {
        if (player == null) return@synchronized
        pos = currentTimeUnlocked()
        dropPlayer(why)
        playRequestedAt = null
        generation++
        if (networkState == NETWORK_LOADING) networkState = NETWORK_IDLE
        if (!paused) { paused = true; fire("pause") }
        deferred = true; defaultStart = pos
        readyState = HAVE_NOTHING; haveFrame = false; metadataReady = false
    }

    /** The element is gone for good (page left). */
    fun release(why: String) = synchronized(this) {
        if (released) return@synchronized
        released = true
        generation++
        dropPlayer(why)
        val l = ArrayList(waiters); waiters.clear()
        for (w in l) w.reject("AbortError", "The page was closed.")
    }

    companion object {
        const val NETWORK_EMPTY = 0; const val NETWORK_IDLE = 1; const val NETWORK_LOADING = 2; const val NETWORK_NO_SOURCE = 3
        const val HAVE_NOTHING = 0; const val HAVE_METADATA = 1; const val HAVE_CURRENT_DATA = 2; const val HAVE_FUTURE_DATA = 3; const val HAVE_ENOUGH_DATA = 4
        const val TICK_MS = 250L
        const val DETACH_RELEASE_MS = 5_000L
        fun shortUrl(u: String): String = if (u.startsWith("data:")) "data:..." else if (u.length > 110) u.take(80) + "..." + u.takeLast(20) else u
    }
}
