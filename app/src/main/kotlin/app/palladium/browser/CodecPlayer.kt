package app.palladium.browser

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.palladium.engine.media.ByteSource
import app.palladium.engine.media.MediaErr
import app.palladium.engine.media.MediaInfo
import app.palladium.engine.media.MediaPlayer
import app.palladium.engine.media.MseStream
import app.palladium.engine.media.PlayerListener
import app.palladium.engine.media.PlayerSource
import app.palladium.engine.media.PlayerStats
import app.palladium.engine.media.Sample
import app.palladium.engine.media.TrackBuffer
import app.palladium.engine.media.VideoFrame
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

/** Where one decoder's coded samples come from. Called on the player thread only. */
internal interface SampleSource {
    val format: MediaFormat
    /** The size of the next sample (not consumed): `>= 0`, [NONE] if it is not here yet, [END] if there is none. */
    fun peekSize(): Int
    /** Copies the next sample to the start of [dst]; returns its presentation time (us). Sets [lastSize] and [lastKey]. */
    fun read(dst: ByteBuffer): Long
    val lastSize: Int
    val lastKey: Boolean
    fun seek(timeUs: Long)
    fun close()
    companion object { const val NONE = -1; const val END = -2 }
}

/** One track of a progressive file, read with its own MediaExtractor (video and audio each have one, so neither waits for the other's reads). */
internal class ExtractorSource(private val ex: MediaExtractor, index: Int, override val format: MediaFormat, private val data: MediaDataSource?) : SampleSource {
    override var lastSize = 0; private set
    override var lastKey = false; private set
    init { ex.selectTrack(index) }
    override fun peekSize(): Int { val s = ex.sampleSize; return if (s < 0) SampleSource.END else s.toInt() }
    override fun read(dst: ByteBuffer): Long {
        val n = ex.readSampleData(dst, 0)
        val t = ex.sampleTime
        lastSize = maxOf(0, n); lastKey = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
        ex.advance()
        return t
    }
    override fun seek(timeUs: Long) { ex.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
    override fun close() { try { ex.release() } catch (e: Throwable) {}; try { data?.close() } catch (e: Throwable) {} }
}

/** One track of a MediaSource: the samples the page appended (demuxed by the engine), taken in decode order. */
internal class StoreSource(private val track: TrackBuffer, override val format: MediaFormat, private val stream: MseStream) : SampleSource {
    override var lastSize = 0; private set
    override var lastKey = false; private set
    private var lastDts = Long.MIN_VALUE
    /** Where playback (re)starts, until the track has data there: samples are taken from the key frame at or before it. */
    private var pendingSeek = 0L
    private var cur: Sample? = null

    override fun peekSize(): Int {
        if (pendingSeek >= 0) {
            if (!track.covers(pendingSeek, 500_000)) return if (stream.ended) SampleSource.END else SampleSource.NONE
            val k = track.keyBefore(pendingSeek) ?: return SampleSource.NONE
            lastDts = k - 1; pendingSeek = -1
        }
        val s = track.after(if (lastDts == Long.MIN_VALUE) -1 else lastDts) ?: return if (stream.ended) SampleSource.END else SampleSource.NONE
        cur = s
        return s.data.size
    }
    override fun read(dst: ByteBuffer): Long {
        val s = cur ?: track.after(lastDts) ?: return 0
        dst.put(s.data); lastSize = s.data.size; lastKey = s.key; lastDts = s.dtsUs; cur = null
        return s.ptsUs
    }
    override fun seek(timeUs: Long) { pendingSeek = maxOf(0L, timeUs); cur = null }
    override fun close() {}
}

/** MediaExtractor's view of the engine's [ByteSource]; a read that has to wait for the network says so, so the player can stop its clock. */
internal class BytesDataSource(private val src: ByteSource, private val beforeWait: () -> Unit, private val afterWait: (Long, Long) -> Unit) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        val cached = src.cached().any { position >= it[0] && position < it[1] }
        val startedAt = if (cached) 0L else SystemClock.elapsedRealtime()
        if (!cached) beforeWait()
        try { val n = src.read(position, buffer, offset, size); return if (n <= 0) -1 else n }
        catch (e: IOException) { return -1 }
        finally { if (!cached) afterWait(position, SystemClock.elapsedRealtime() - startedAt) }
    }
    override fun getSize(): Long = src.size
    override fun close() {}
}

/** A system-clock timeline for playback without sound. */
private class WallClock {
    private var baseUs = 0L; private var baseNs = 0L; var running = false; var speed = 1.0
    fun start(posUs: Long) { baseUs = posUs; baseNs = System.nanoTime(); running = true }
    fun stop(): Long { val p = nowUs(); running = false; baseUs = p; return p }
    fun nowUs(): Long = if (running) baseUs + ((System.nanoTime() - baseNs) / 1000.0 * speed).toLong() else baseUs
    fun changeSpeed(s: Double) { if (running) { baseUs = nowUs(); baseNs = System.nanoTime() }; speed = s }
}

/**
 * One element's player: demuxed samples go to MediaCodec decoders (ByteBuffer output), sound to an AudioTrack, pictures to Bitmaps. One thread
 * runs everything (commands, feeding, draining, pacing); the master clock is the AudioTrack's playback head when there is sound, else the system
 * clock. Late pictures are dropped (counted), the clock stops when data runs out ("waiting") and a seek flushes both decoders and starts at the
 * key frame before the target. See NOTES-media.md.
 */
internal class CodecPlayer(
    private val ctx: Context, private val platform: AndroidMediaPlatform, private val source: PlayerSource, private val listener: PlayerListener,
    private val label: String, private val log: (String) -> Unit,
) : MediaPlayer {
    override val stats = PlayerStats()
    private sealed class Cmd {
        object Play : Cmd(); object Pause : Cmd(); object ExternalPause : Cmd()
        class Seek(val us: Long) : Cmd(); class Volume(val v: Double) : Cmd(); class Rate(val r: Double) : Cmd()
    }
    private val cmds = ConcurrentLinkedQueue<Cmd>()
    @Volatile private var stop = false
    @Volatile private var posUs = 0L
    @Volatile private var frameRef: VideoFrame? = null
    private val thread = Thread({ run() }, "palladium-player-$label")

    // ------------------------------------------------------------------ MediaPlayer (any thread)
    override fun play() { cmds.add(Cmd.Play) }
    override fun pause() { cmds.add(Cmd.Pause) }
    override fun seek(sec: Double) { cmds.add(Cmd.Seek((sec * 1e6).toLong().coerceAtLeast(0))) }
    override fun setVolume(v: Double) { cmds.add(Cmd.Volume(v)) }
    override fun setRate(r: Double) { cmds.add(Cmd.Rate(r)) }
    override val position: Double get() = posUs / 1e6
    override val frame: VideoFrame? get() = frameRef
    override fun buffered(): List<DoubleArray> {
        val s = source
        if (s is PlayerSource.Stream) return s.source.buffered()
        return progressiveBuffered()
    }
    /** Stops the player thread, which frees the decoders, the AudioTrack and the bitmaps as it ends; the network is cut at once so a read that waits does not hold it. */
    override fun release() {
        if (stop) return
        stop = true; cmds.clear()
        try { (source as? PlayerSource.Progressive)?.bytes?.close() } catch (e: Throwable) {}
        thread.interrupt()
    }

    // ------------------------------------------------------------------ state of the player thread
    private var vp: VideoPipe? = null
    private var ap: AudioPipe? = null
    private var durationUs = 0L
    private var playing = false
    private var started = false
    private var starved = false
    private var seeking = false
    private var seekTargetUs = 0L
    private var pausedPosUs = 0L
    private var ended = false
    private var volume = 1.0
    private var rate = 1.0
    private var openedOk = false
    private var firstFrameSent = false
    private val wall = WallClock()
    private val sources = ArrayList<SampleSource>()

    private fun progressiveBuffered(): List<DoubleArray> {
        val b = (source as? PlayerSource.Progressive)?.bytes ?: return emptyList()
        val size = b.size; val dur = durationUs
        if (size <= 0 || dur <= 0) return emptyList()
        // bytes to time: a file's bytes are spread over its duration about evenly
        return b.cached().map { doubleArrayOf(it[0].toDouble() / size * dur / 1e6, it[1].toDouble() / size * dur / 1e6) }
    }

    private fun run() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) } catch (e: Throwable) {}   // sound must not wait for the page's busy threads
        try {
            if (!open()) return
            openedOk = true
            loop()
        } catch (e: InterruptedException) {
        } catch (e: Throwable) {
            if (!stop) { log("media: $label player failed: $e"); try { listener.error(if (openedOk) MediaErr.DECODE else MediaErr.SRC_NOT_SUPPORTED, e.javaClass.simpleName + ": " + (e.message ?: "")) } catch (x: Throwable) {} }
        } finally { cleanup() }
    }

    // ------------------------------------------------------------------ opening
    private fun videoFormat(f: app.palladium.engine.media.TrackFormat): MediaFormat {
        val m = MediaFormat.createVideoFormat(f.codecMime, maxOf(16, f.width), maxOf(16, f.height))
        f.csd.forEachIndexed { i, b -> m.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
        return m
    }
    private fun audioFormat(f: app.palladium.engine.media.TrackFormat): MediaFormat {
        val m = MediaFormat.createAudioFormat(f.codecMime, if (f.sampleRate > 0) f.sampleRate else 44100, if (f.channels > 0) f.channels else 2)
        f.csd.forEachIndexed { i, b -> m.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
        return m
    }

    private fun open(): Boolean {
        var vSrc: SampleSource? = null; var aSrc: SampleSource? = null
        var width = 0; var height = 0
        val s = source
        if (s is PlayerSource.Progressive) {
            val probe = MediaExtractor()
            fun bytes() = BytesDataSource(s.bytes, ::beforeRangeWait, ::afterRangeWait)
            probe.setDataSource(bytes())
            var vIdx = -1; var aIdx = -1
            for (i in 0 until probe.trackCount) {
                val f = probe.getTrackFormat(i); val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) durationUs = maxOf(durationUs, f.getLong(MediaFormat.KEY_DURATION))
                if (m.startsWith("video/") && vIdx < 0 && platform.canDecode(m)) { vIdx = i; width = f.getInteger(MediaFormat.KEY_WIDTH); height = f.getInteger(MediaFormat.KEY_HEIGHT) }
                else if (m.startsWith("audio/") && aIdx < 0 && platform.canDecode(m)) aIdx = i
            }
            if (vIdx < 0 && aIdx < 0) { probe.release(); fail(MediaErr.SRC_NOT_SUPPORTED, "no decoder on this device for the tracks of this file"); return false }
            var first = true
            fun make(idx: Int): SampleSource {
                val ex = if (first) probe else MediaExtractor().also { it.setDataSource(bytes()) }
                val ds = null
                first = false
                return ExtractorSource(ex, idx, ex.getTrackFormat(idx), ds)
            }
            if (vIdx >= 0) vSrc = make(vIdx)
            if (aIdx >= 0) aSrc = make(aIdx)
            if (vSrc == null && aSrc == null) { probe.release(); return false }
        } else if (s is PlayerSource.Stream) {
            val st = s.source
            // wait for the init segments: the tracks (and the decoders they need) are known then
            while (!stop) {
                if (st.initDone() && (st.videoTrack() != null || st.audioTrack() != null)) break
                if (st.ended) { fail(MediaErr.SRC_NOT_SUPPORTED, "the media source ended without a track"); return false }
                Thread.sleep(20)
            }
            if (stop) return false
            st.videoTrack()?.let { t -> if (platform.canDecode(t.format.codecMime)) { vSrc = StoreSource(t, videoFormat(t.format), st); width = t.format.width; height = t.format.height } }
            st.audioTrack()?.let { t -> if (platform.canDecode(t.format.codecMime)) aSrc = StoreSource(t, audioFormat(t.format), st) }
            if (vSrc == null && aSrc == null) { fail(MediaErr.SRC_NOT_SUPPORTED, "no decoder on this device for the tracks of this stream"); return false }
            val d = st.durationSec
            durationUs = if (d.isNaN() || d.isInfinite()) 0L else (d * 1e6).toLong()
        }
        vSrc?.let { sources.add(it); vp = VideoPipe(it, width, height) }
        aSrc?.let { sources.add(it); ap = AudioPipe(it) }
        val v = vp; val a = ap
        stats.decoder = listOfNotNull(v?.codec?.name, a?.codec?.name).joinToString(" + ")
        stats.codec = listOfNotNull(v?.mime, a?.mime).joinToString(" + ")
        val dur = if (source is PlayerSource.Stream) (source.source.durationSec) else durationUs / 1e6
        listener.metadata(MediaInfo(if (durationUs <= 0 && source is PlayerSource.Progressive) Double.NaN else dur, if (v != null) width else 0, if (v != null) height else 0, v != null, a != null, v?.mime ?: "", a?.mime ?: "", stats.decoder))
        return true
    }

    private fun fail(code: Int, msg: String) { log("media: $label cannot open: $msg"); listener.error(code, msg) }

    /** A read waits for the network (called on the player thread from inside the extractor). */
    private fun beforeRangeWait() {
        if (ap == null && started) pausedPosUs = wall.stop()
    }

    private fun afterRangeWait(offset: Long, elapsedMs: Long) {
        if (ap == null && started && playing) wall.start(pausedPosUs)
        if (!playing || !started || elapsedMs <= 200) return
        val queuedMs = ap?.let { audio -> runCatching { audio.unplayedFrames().coerceAtLeast(0) * 1000 / audio.rate }.getOrNull() }
        val audio = queuedMs?.let { " | audio queued $it ms" } ?: ""
        log("media: $label range read waited $elapsedMs ms | offset $offset | playback ${posUs / 1000} ms$audio")
        // Keep the long range-read stall count comparable with earlier self-tests.
        listener.waiting(true); listener.waiting(false)
    }

    // ------------------------------------------------------------------ the loop
    private fun loop() {
        while (!stop) {
            var did = processCommands()
            if (stop) break
            val v = vp; val a = ap
            if (v != null) { did = v.feed() or did; did = v.drain() or did }
            if (a != null) { did = a.feed() or did; did = a.drain() or did }
            did = update() or did
            posUs = when { seeking -> seekTargetUs; started -> clockUs(); else -> pausedPosUs }
            if (!did) Thread.sleep(if (playing && started) 4 else 15)
        }
    }

    private fun clockUs(): Long {
        val a = ap
        if (a != null) return if (a.startPts >= 0) a.clockUs() else pausedPosUs
        return wall.nowUs()
    }

    private fun processCommands(): Boolean {
        var did = false
        while (true) {
            val c = cmds.poll() ?: return did
            did = true
            when (c) {
                Cmd.Play -> { playing = true; if (volume > 0 && ap != null) requestFocus(); ended = false }
                Cmd.Pause -> { playing = false; pauseClock(); abandonFocus() }
                Cmd.ExternalPause -> { if (playing) { playing = false; pauseClock(); abandonFocus(); listener.pausedByPlatform("audio focus lost") } }
                is Cmd.Seek -> doSeek(c.us)
                is Cmd.Volume -> { volume = c.v; ap?.setVolume(c.v); if (c.v > 0 && playing && ap != null) requestFocus() }
                is Cmd.Rate -> { rate = c.r; wall.changeSpeed(c.r); ap?.setRate(c.r) }
            }
        }
    }

    private fun pauseClock() {
        if (started) { pausedPosUs = clockUs(); started = false }
        ap?.pauseTrack(); wall.stop()
    }

    private fun startClock() {
        started = true
        val a = ap
        if (a != null) a.playTrack() else wall.start(pausedPosUs)
    }

    private fun doSeek(targetUs: Long) {
        val t = if (durationUs > 0) minOf(targetUs, durationUs) else targetUs
        pauseClock()
        seeking = true; seekTargetUs = t; pausedPosUs = t; ended = false; starved = false
        vp?.seek(t); ap?.seek(t)
    }

    /** Starting, stopping on starvation, finishing a seek, the end. */
    private fun update(): Boolean {
        var did = false
        val v = vp; val a = ap
        // a seek is done when the picture (or, for audio only, the sound) at the target is ready
        if (seeking) {
            val ready = if (v != null) v.shownFirst || v.eosOut else (a?.unplayedFrames() ?: 0) > 0 || (a?.eosOut == true)
            if (ready) { seeking = false; did = true; listener.seeked() }
        }
        if (!firstFrameSent && !seeking) {
            val ready = if (v != null) v.shownFirst else (a != null && a.unplayedFrames() > 0)
            if (ready) { firstFrameSent = true; stats.firstFrameMs = SystemClock.elapsedRealtime() - stats.startedAtMs; listener.firstFrame(); did = true }
        }
        if (playing && !started && !seeking && !ended) {
            if (starved && starvationReason() == null) { starved = false; listener.waiting(false); did = true }
            val primed = (v == null || v.shownFirst) && (a == null || a.unplayedFrames() >= a.rate / 10 || a.eosOut)
            if (!starved && primed) { startClock(); did = true }
        } else if (playing && started && !seeking && !ended) {
            val starvation = starvationReason()
            if (starvation != null) {
                log("media: $label decoder data starvation | $starvation | playback ${posUs / 1000} ms")
                pauseClock(); starved = true; listener.waiting(true); did = true
            }
            else if (isFinished()) { ended = true; pausedPosUs = if (durationUs > 0) durationUs else clockUs(); pauseClock(); listener.ended(); did = true }
        }
        return did
    }

    private fun starvationReason(): String? {
        val v = vp; val a = ap
        if (v != null && v.noData && v.pendIdx < 0 && SystemClock.elapsedRealtime() - v.lastOutputMs > 300) return "video samples unavailable"
        if (a != null && a.noData && !a.eosOut && a.unplayedFrames() < a.rate / 20) return "audio samples unavailable"
        return null
    }

    private fun isFinished(): Boolean {
        val v = vp; val a = ap
        val vDone = v == null || v.eosOut
        val aDone = a == null || (a.eosOut && a.unplayedFrames() <= 0)
        return vDone && aDone
    }

    // ------------------------------------------------------------------ audio focus
    private var holdsFocus = false
    private fun requestFocus() {
        if (holdsFocus) return
        holdsFocus = true
        AudioFocusHub.acquire(ctx, this, { cmds.add(Cmd.ExternalPause) }, { log("media: $label audio focus: $it") })
    }
    private fun abandonFocus() { if (!holdsFocus) return; holdsFocus = false; AudioFocusHub.release(ctx, this) }

    // ------------------------------------------------------------------ decoder pipes
    private abstract inner class Pipe(val src: SampleSource, val mime: String) {
        val codec: MediaCodec = MediaCodec.createDecoderByType(mime)
        var eosIn = false; var eosOut = false; var noData = false
        var pendIdx = -1; val pendInfo = MediaCodec.BufferInfo()
        var discardBefore = 0L
        protected var flushedAfterEos = false

        abstract fun configure()

        fun feed(): Boolean {
            var did = false; var n = 0
            while (!eosIn && n++ < 8) {
                val size = src.peekSize()
                if (size == SampleSource.NONE) { noData = true; return did }
                noData = false
                val idx = codec.dequeueInputBuffer(0)
                if (idx < 0) return did
                val buf = codec.getInputBuffer(idx) ?: return did
                if (size == SampleSource.END) { codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true; return true }
                buf.clear()
                if (size > buf.capacity()) {
                    // a sample this decoder's input cannot hold: dropped (the decoder gets an empty buffer)
                    src.read(ByteBuffer.allocate(size)); log("media: $label dropped a $size byte sample (input buffer ${buf.capacity()})")
                    codec.queueInputBuffer(idx, 0, 0, 0, 0)
                } else {
                    val pts = src.read(buf)
                    codec.queueInputBuffer(idx, 0, src.lastSize, pts, if (src.lastKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                }
                did = true
            }
            return did
        }

        abstract fun drain(): Boolean

        open fun seek(targetUs: Long) {
            if (pendIdx >= 0) { try { codec.releaseOutputBuffer(pendIdx, false) } catch (e: Throwable) {}; pendIdx = -1 }
            codec.flush()
            if (eosIn) { try { codec.start() } catch (e: IllegalStateException) {} }
            eosIn = false; eosOut = false; noData = false
            discardBefore = targetUs
            src.seek(targetUs)
        }

        fun close() { try { codec.stop() } catch (e: Throwable) {}; try { codec.release() } catch (e: Throwable) {}; src.close() }
    }

    private inner class VideoPipe(src: SampleSource, private val w0: Int, private val h0: Int) : Pipe(src, src.format.getString(MediaFormat.KEY_MIME)!!) {
        var shownFirst = false
        var lastOutputMs = SystemClock.elapsedRealtime()
        private var lastShownMs = 0L
        private val bitmaps = arrayOfNulls<Bitmap>(3)
        private var bitmapIdx = 0
        private var bw = 0; private var bh = 0
        private var seq = 0L
        private val conv = YuvConverter()

        init { configure() }
        override fun configure() {
            val f = src.format
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            if (!f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(256 * 1024, w0 * h0))
            codec.configure(f, null, null, 0)
            codec.start()
        }

        override fun seek(targetUs: Long) { super.seek(targetUs); shownFirst = false }

        override fun drain(): Boolean {
            var did = false
            while (true) {
                if (pendIdx < 0) {
                    val i = codec.dequeueOutputBuffer(pendInfo, 0)
                    when {
                        i == MediaCodec.INFO_TRY_AGAIN_LATER -> return did
                        i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || i == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> { did = true; continue }
                        i >= 0 -> { pendIdx = i; did = true; lastOutputMs = SystemClock.elapsedRealtime() }
                        else -> return did
                    }
                }
                if (pendInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && pendInfo.size == 0) { codec.releaseOutputBuffer(pendIdx, false); pendIdx = -1; eosOut = true; return true }
                val pts = pendInfo.presentationTimeUs
                if (pts < discardBefore - 1000) { codec.releaseOutputBuffer(pendIdx, false); pendIdx = -1; continue }   // decoded to reach the target, never shown
                val now = SystemClock.elapsedRealtime()
                if (!shownFirst) { present(); shownFirst = true; return true }
                if (!started) return did   // paused or waiting for data: the picture on screen stays
                val clock = clockUs()
                val late = clock - pts
                if (late < -8_000) return did   // not due yet
                if (late > 90_000 && now - lastShownMs < 150) {
                    codec.releaseOutputBuffer(pendIdx, false); pendIdx = -1; stats.dropped++; did = true; continue
                }
                present(); did = true
                if (pendInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eosOut = true
            }
        }

        private fun present() {
            val idx = pendIdx; pendIdx = -1
            try {
                val img = codec.getOutputImage(idx)
                if (img == null) { codec.releaseOutputBuffer(idx, false); if (stats.decoded == 0) throw IllegalStateException("the decoder gives no image"); return }
                try {
                    val crop = img.cropRect
                    val cw = crop.width(); val ch = crop.height()
                    val step = maxOf(1, (cw + MAX_OUT_W - 1) / MAX_OUT_W)
                    val ow = cw / step and 1.inv(); val oh = ch / step and 1.inv()
                    if (ow <= 0 || oh <= 0) return
                    if (bw != ow || bh != oh) { for (i in bitmaps.indices) { bitmaps[i]?.recycle(); bitmaps[i] = null }; bw = ow; bh = oh }
                    bitmapIdx = (bitmapIdx + 1) % bitmaps.size
                    val bmp = bitmaps[bitmapIdx] ?: Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888).also { bitmaps[bitmapIdx] = it }
                    conv.convert(img, crop.left, crop.top, step, ow, oh, cw >= 1280)
                    bmp.setPixels(conv.pixels, 0, ow, 0, 0, ow, oh)
                    frameRef = VideoFrame(bmp, ow, oh, ++seq)
                    stats.decoded++
                    lastShownMs = SystemClock.elapsedRealtime()
                } finally { img.close() }
                codec.releaseOutputBuffer(idx, false)
            } finally { }
            listener.frame()
        }

        fun releaseBitmaps() { for (i in bitmaps.indices) { bitmaps[i]?.recycle(); bitmaps[i] = null }; frameRef = null }
    }

    private inner class AudioPipe(src: SampleSource) : Pipe(src, src.format.getString(MediaFormat.KEY_MIME)!!) {
        var track: AudioTrack? = null
        var rate = 44100; private var channels = 2; private var frameBytes = 4
        var startPts = -1L
        private var framesWritten = 0L
        private var headBase = 0L
        private var pendOff = 0
        private var volumeSet = 1f

        init { configure() }
        override fun configure() { codec.configure(src.format, null, null, 0); codec.start() }

        private fun head(): Long = (track?.playbackHeadPosition ?: 0).toLong() and 0xFFFFFFFFL
        fun unplayedFrames(): Long = if (track == null || startPts < 0) 0 else framesWritten - (head() - headBase)
        fun clockUs(): Long = startPts + (head() - headBase) * 1_000_000L / rate

        fun setVolume(v: Double) { volumeSet = v.toFloat(); try { track?.setVolume(volumeSet) } catch (e: Throwable) {} }
        private var speedSet = 1.0
        fun setRate(r: Double) {
            // setting playback params on a paused track can start it on some devices: only when the speed is not normal (or was changed)
            if (r == speedSet) return
            speedSet = r
            try { track?.playbackParams = PlaybackParams().setSpeed(r.toFloat()).setPitch(1f) } catch (e: Throwable) {}
        }
        fun playTrack() { try { track?.play() } catch (e: Throwable) {} }
        fun pauseTrack() { try { if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) track?.pause() } catch (e: Throwable) {} }

        override fun seek(targetUs: Long) {
            super.seek(targetUs)
            try { track?.pause(); track?.flush() } catch (e: Throwable) {}
            startPts = -1; framesWritten = 0; headBase = head(); pendOff = 0
        }

        private fun onFormat(f: MediaFormat) {
            rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            frameBytes = channels * (if (enc == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2)
            val mask = when (channels) { 1 -> AudioFormat.CHANNEL_OUT_MONO; 2 -> AudioFormat.CHANNEL_OUT_STEREO; 4 -> AudioFormat.CHANNEL_OUT_QUAD; 6 -> AudioFormat.CHANNEL_OUT_5POINT1; else -> throw IllegalStateException("$channels audio channels") }
            val min = AudioTrack.getMinBufferSize(rate, mask, enc)
            track?.release()
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(enc).build())
                .setBufferSizeInBytes(maxOf(min * 2, rate * frameBytes / 3)).setTransferMode(AudioTrack.MODE_STREAM).build()
            track = t; t.setVolume(volumeSet)
            if (speedSet != 1.0) { try { t.playbackParams = PlaybackParams().setSpeed(speedSet.toFloat()).setPitch(1f) } catch (e: Throwable) {} }
            headBase = head(); framesWritten = 0; startPts = -1
        }

        override fun drain(): Boolean {
            var did = false
            while (true) {
                if (pendIdx < 0) {
                    val i = codec.dequeueOutputBuffer(pendInfo, 0)
                    when {
                        i == MediaCodec.INFO_TRY_AGAIN_LATER -> return did
                        i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { onFormat(codec.outputFormat); did = true; continue }
                        i == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                        i >= 0 -> { pendIdx = i; pendOff = pendInfo.offset; did = true }
                        else -> return did
                    }
                }
                val eos = pendInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val t = track
                if (pendInfo.size == 0 || t == null || pendInfo.presentationTimeUs < discardBefore - 1000) {
                    codec.releaseOutputBuffer(pendIdx, false); pendIdx = -1; if (eos) { eosOut = true; return true }; continue
                }
                if (startPts < 0) { startPts = pendInfo.presentationTimeUs; framesWritten = 0; headBase = head() }
                val out = codec.getOutputBuffer(pendIdx)!!
                val end = pendInfo.offset + pendInfo.size
                out.limit(end); out.position(pendOff)
                val w = t.write(out, end - pendOff, AudioTrack.WRITE_NON_BLOCKING)
                if (w < 0) throw IllegalStateException("AudioTrack.write returned $w")
                if (w > 0) { pendOff += w; framesWritten += w / frameBytes; did = true }
                if (pendOff >= end) { codec.releaseOutputBuffer(pendIdx, false); pendIdx = -1; if (eos) eosOut = true } else return did
            }
        }

        fun releaseTrack() { try { track?.pause() } catch (e: Throwable) {}; try { track?.release() } catch (e: Throwable) {}; track = null }
    }

    // ------------------------------------------------------------------ cleanup
    private fun cleanup() {
        stop = true
        abandonFocus()
        try { vp?.close() } catch (e: Throwable) {}
        try { ap?.close() } catch (e: Throwable) {}
        try { ap?.releaseTrack() } catch (e: Throwable) {}
        try { vp?.releaseBitmaps() } catch (e: Throwable) {}
        try { (source as? PlayerSource.Progressive)?.bytes?.close() } catch (e: Throwable) {}
        sources.clear(); vp = null; ap = null
    }

    private companion object { const val MAX_OUT_W = 960 }

    // last member: the thread starts only when every field above has its initial value
    init { (source as? PlayerSource.Progressive)?.let { p -> stats.io = { p.bytes.describe() } }; stats.startedAtMs = SystemClock.elapsedRealtime(); thread.isDaemon = true; thread.start() }
}

/** Planar or semi-planar 8-bit YUV 4:2:0 [android.media.Image]s to ARGB, optionally every [step]th pixel (a cheap downscale). */
internal class YuvConverter {
    var pixels = IntArray(0)
    private var yArr = ByteArray(0); private var uArr = ByteArray(0); private var vArr = ByteArray(0)

    private fun copy(b: ByteBuffer, into: ByteArray): ByteArray {
        val d = b.duplicate(); val n = d.remaining()
        val a = if (into.size >= n) into else ByteArray(n)
        d.get(a, 0, n)
        return a
    }

    fun convert(img: android.media.Image, left: Int, top: Int, step: Int, ow: Int, oh: Int, hd: Boolean) {
        if (pixels.size < ow * oh) pixels = IntArray(ow * oh)
        val p = img.planes
        yArr = copy(p[0].buffer, yArr); uArr = copy(p[1].buffer, uArr); vArr = copy(p[2].buffer, vArr)
        val yRow = p[0].rowStride; val uRow = p[1].rowStride; val vRow = p[2].rowStride; val uPix = p[1].pixelStride; val vPix = p[2].pixelStride
        // BT.601 for SD, BT.709 for HD; limited range, 16.16 fixed point
        val rv: Int; val gu: Int; val gv: Int; val bu: Int
        if (hd) { rv = 114819; gu = 13624; gv = 34130; bu = 135595 } else { rv = 104597; gu = 25675; gv = 53279; bu = 132201 }
        val ys = 76309
        var o = 0
        for (oy in 0 until oh) {
            val sy = top + oy * step
            val yOff = sy * yRow; val uOff = (sy shr 1) * uRow; val vOff = (sy shr 1) * vRow
            for (ox in 0 until ow) {
                val sx = left + ox * step
                val y = ((yArr[yOff + sx].toInt() and 0xFF) - 16).coerceAtLeast(0) * ys
                val cu = (uArr[uOff + (sx shr 1) * uPix].toInt() and 0xFF) - 128
                val cv = (vArr[vOff + (sx shr 1) * vPix].toInt() and 0xFF) - 128
                var r = (y + rv * cv) shr 16; var g = (y - gu * cu - gv * cv) shr 16; var b = (y + bu * cu) shr 16
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                pixels[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

/**
 * One audio focus request for the whole app, shared by every playing element. A request per player made the second one take focus from the first
 * (Android sends the first a LOSS), so a page with two sounds playing, a video and an audio clip, paused one of them. Browsers hold one focus for
 * the page. Players join with [acquire] and leave with [release]; focus is abandoned when the last one leaves; a loss from outside (a call, another
 * app) pauses every holder.
 */
object AudioFocusHub {
    private val lock = Any()
    private val holders = LinkedHashMap<Any, () -> Unit>()
    private var request: AudioFocusRequest? = null
    private var manager: AudioManager? = null

    private val listener = AudioManager.OnAudioFocusChangeListener { c ->
        if (c == AudioManager.AUDIOFOCUS_LOSS || c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            val lost = synchronized(lock) { val l = holders.values.toList(); holders.clear(); request = null; l }
            for (cb in lost) cb()
        }
    }

    fun acquire(ctx: Context, who: Any, onLoss: () -> Unit, onError: (String) -> Unit) {
        synchronized(lock) {
            holders[who] = onLoss
            if (request != null) return
            val m = manager ?: (ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also { manager = it } ?: return
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper())).build()
            try { m.requestAudioFocus(r); request = r } catch (e: Throwable) { onError(e.toString()) }
        }
    }

    fun release(ctx: Context, who: Any) {
        synchronized(lock) {
            if (holders.remove(who) == null || holders.isNotEmpty()) return
            val r = request ?: return
            request = null
            try { manager?.abandonAudioFocusRequest(r) } catch (e: Throwable) {}
        }
    }
}
