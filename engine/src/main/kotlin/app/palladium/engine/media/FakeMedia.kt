package app.palladium.engine.media

/**
 * A media platform that decodes nothing and lets a test (or a desktop tool) say what the decoder would report: metadata, the first picture,
 * progress, the end, errors. Players it makes are listed in [players]. Used by the engine's tests and by the desktop tools; the app has its own.
 */
class FakeMediaPlatform(
    /** Platform codec MIME types that "decode" (`video/avc`...). */
    val decoders: MutableSet<String> = mutableSetOf("video/avc", "audio/mp4a-latm", "video/x-vnd.on2.vp9", "audio/opus", "audio/mpeg"),
    val containers: MutableSet<String> = mutableSetOf("video/mp4", "audio/mp4", "video/webm", "audio/webm", "audio/mpeg", "audio/ogg", "audio/wav"),
    /** When true a player reports metadata and its first frame as soon as it is made (the way a quick decoder would). */
    var auto: Boolean = false,
    var autoInfo: MediaInfo = MediaInfo(10.0, 320, 180, hasVideo = true, hasAudio = true, videoCodec = "avc1", audioCodec = "mp4a", decoder = "fake"),
) : MediaPlatform {
    val players = java.util.concurrent.CopyOnWriteArrayList<FakePlayer>()
    @Volatile var visible = true
    @Volatile var failCreate: String? = null

    /**
     * What the fake decoders accept beyond the type, declared like a phone's `MediaCodecList` profile and level lists: by default H.264 up to High profile
     * level 5.2, VP9 profiles 0 and 2 (10-bit, HDR) up to level 6.2, any HEVC or AV1 the test has added to [decoders]. A test replaces it.
     */
    @Volatile var specFilter: (CodecSpec) -> Boolean = { c ->
        when (c.family) {
            "avc" -> c.profile in setOf(66, 77, 88, 100) && c.level <= 52
            "vp9" -> c.profile in setOf(0, 2) && c.level <= 62
            else -> true
        }
    }
    /** The biggest frame and frame rate the fake video decoders take, and whether they count as hardware. */
    @Volatile var maxWidth = 3840
    @Volatile var maxHeight = 2160
    @Volatile var maxFrameRate = 60.0
    @Volatile var hardware = true

    override fun canDecode(codecMime: String) = codecMime in decoders
    override fun decodes(codec: CodecSpec) = canDecode(codec.mime) && specFilter(codec)
    override fun canDecodeSize(codec: CodecSpec, width: Int, height: Int, frameRate: Double, bitrate: Long) =
        (width <= maxWidth && height <= maxHeight || width <= maxHeight && height <= maxWidth) && frameRate <= maxFrameRate
    override fun isHardwareDecoder(codec: CodecSpec) = hardware && codec.family != "opus" && codec.family != "vorbis" && codec.family != "flac"
    override fun canOpenContainer(mime: String) = mime in containers
    override fun create(source: PlayerSource, listener: PlayerListener, label: String): MediaPlayer {
        failCreate?.let { throw IllegalStateException(it) }
        val p = FakePlayer(source, listener, label)
        players.add(p)
        if (auto) { p.metadata(autoInfo); p.firstFrame(); p.buffer(0.0, autoInfo.durationSec) }
        return p
    }
    override fun appVisible(v: Boolean) { visible = v }

    class FakePlayer(val source: PlayerSource, private val l: PlayerListener, val label: String) : MediaPlayer {
        @Volatile var playing = false
        @Volatile var released = false
        @Volatile var pos = 0.0
        @Volatile var volumeSet = 1.0
        @Volatile var rateSet = 1.0
        @Volatile var lastSeek = Double.NaN
        @Volatile var autoSeeked = true
        private var ranges: List<DoubleArray> = emptyList()
        override val stats = PlayerStats().also { it.decoder = "fake"; it.codec = "fake/video" }
        @Volatile private var f: VideoFrame? = null

        override fun play() { playing = true }
        override fun pause() { playing = false }
        override fun seek(sec: Double) { lastSeek = sec; pos = sec; if (autoSeeked) l.seeked() }
        override fun setVolume(v: Double) { volumeSet = v }
        override fun setRate(r: Double) { rateSet = r }
        override val position: Double get() = pos
        override fun buffered(): List<DoubleArray> = ranges
        override val frame: VideoFrame? get() = f
        override fun release() { released = true; playing = false }

        // what a test makes the "decoder" report
        fun metadata(info: MediaInfo) = l.metadata(info)
        fun firstFrame() { f = VideoFrame("frame", 320, 180, 1); stats.decoded++; l.firstFrame(); l.frame() }
        fun newFrame() { f = VideoFrame("frame", 320, 180, (f?.seq ?: 0) + 1); stats.decoded++; l.frame() }
        fun buffer(from: Double, to: Double) { ranges = listOf(doubleArrayOf(from, to)); l.progress() }
        fun starve(on: Boolean) = l.waiting(on)
        fun reachEnd() { pos = ranges.lastOrNull()?.get(1) ?: pos; l.ended() }
        fun seekDone() = l.seeked()
        fun fail(code: Int, msg: String) = l.error(code, msg)
    }
}
