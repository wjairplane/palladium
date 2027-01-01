package app.palladium.engine.media

internal const val PLAYBACK_PREFETCH_BYTES = 16L * 1024 * 1024

/*
 * What the engine and the platform say to each other about audio and video (see NOTES-media.md).
 * The engine owns the element (state, events, promises, networking, MSE buffers, demuxing of fragmented MP4 and WebM);
 * the platform owns decoding and output (android.media). Nothing here depends on Android.
 */

/** What a player learned about a resource when it read its headers. */
class MediaInfo(
    val durationSec: Double,
    val width: Int = 0, val height: Int = 0,
    val hasVideo: Boolean = false, val hasAudio: Boolean = false,
    val videoCodec: String = "", val audioCodec: String = "", val decoder: String = "",
)

/** One decoded picture the page can draw: [handle] is whatever the platform's `Gfx.drawImage` takes (an Android Bitmap). */
class VideoFrame(val handle: Any, val width: Int, val height: Int, val seq: Long = 0)

/** Counters a player keeps for the `media:` diagnostics line. */
class PlayerStats {
    @Volatile var firstFrameMs = -1L
    @Volatile var stalls = 0
    @Volatile var dropped = 0
    @Volatile var decoded = 0
    @Volatile var decoder = ""
    @Volatile var codec = ""
    @Volatile var startedAtMs = 0L
    /** What the network did for this player (requests, bytes, time), for the log; empty if unknown. */
    @Volatile var io: () -> String = { "" }
}

/** MediaError codes. */
object MediaErr { const val ABORTED = 1; const val NETWORK = 2; const val DECODE = 3; const val SRC_NOT_SUPPORTED = 4 }

/** A player's calls back into the element; any thread. */
interface PlayerListener {
    /** The headers are read: duration, size and tracks are known. */
    fun metadata(info: MediaInfo)
    /** The first picture (or, for audio, the first sound) is ready: HAVE_CURRENT_DATA. */
    fun firstFrame()
    /** Playback stopped for lack of data ([starved] true) or went on again (false). */
    fun waiting(starved: Boolean)
    /** The end was reached. */
    fun ended()
    /** A seek finished: the picture at the new position is ready. */
    fun seeked()
    /** Opening or decoding failed for good; [code] is a [MediaErr]. */
    fun error(code: Int, message: String)
    /** A new picture can be drawn. */
    fun frame()
    /** More data arrived (the buffered ranges changed). */
    fun progress()
    /** The platform stopped playback (another app took the audio focus, a call): the element pauses and the page sees `pause`. */
    fun pausedByPlatform(reason: String)
}

/** Random access to the bytes of a progressive resource, filled over the network by the engine (cookies, headers and referrer rules of the page). */
interface ByteSource {
    /** Total length in bytes, or -1 if the server did not say. */
    val size: Long
    val contentType: String
    /** Reads up to [len] bytes at [pos]; blocks until some arrive; -1 at the end. */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    /** Byte ranges held in memory now, as [start, end) pairs. */
    fun cached(): List<LongArray>
    /** Ask for [bytes] after [pos] to be loaded in the background. */
    fun prefetch(pos: Long, bytes: Long) {}
    /** Requests and bytes so far, for the diagnostics line. */
    fun describe(): String = ""
    fun close()
}

/** A running player for one element. Created by [MediaPlatform.create]; every method may be called from any thread. */
interface MediaPlayer {
    fun play()
    fun pause()
    fun seek(sec: Double)
    /** 0..1, already 0 when muted. */
    fun setVolume(v: Double)
    fun setRate(r: Double)
    /** The playback position in seconds. */
    val position: Double
    /** Seconds that are available to play, as [start, end] pairs (progressive resources: from the downloaded bytes). */
    fun buffered(): List<DoubleArray>
    /** The newest picture, or null. */
    val frame: VideoFrame?
    val stats: PlayerStats
    /** Frees decoders, output and threads; idempotent. */
    fun release()
}

/** What a player is asked to play. */
sealed class PlayerSource {
    /** A whole file the platform demuxes itself (MediaExtractor on Android). */
    class Progressive(val bytes: ByteSource, val mime: String) : PlayerSource()
    /** Samples the engine demuxed from MediaSource buffers. */
    class Stream(val source: MseStream) : PlayerSource()
}

/** The platform's media services. */
interface MediaPlatform {
    /** True if a decoder for the platform MIME type (`video/avc`, `audio/mp4a-latm`...) exists on this device. */
    fun canDecode(codecMime: String): Boolean
    /**
     * True if a decoder takes this codec as the codec string says it: its profile and level (the numbers of [CodecSpec]) and bit depth, not only its type.
     * The default knows nothing beyond [canDecode]; the Android platform asks `MediaCodecList`'s profile and level lists.
     */
    fun decodes(codec: CodecSpec): Boolean = canDecode(codec.mime)
    /** True if a decoder for [codec] handles frames of [width] x [height] at [frameRate] (0: not said) and [bitrate] bits per second (0: not said). Default: yes. */
    fun canDecodeSize(codec: CodecSpec, width: Int, height: Int, frameRate: Double, bitrate: Long): Boolean = true
    /** True if the decoder it would use is hardware (`powerEfficient` in the Media Capabilities API). Default: no. */
    fun isHardwareDecoder(codec: CodecSpec): Boolean = false
    /** True if progressive files of this container MIME type (`video/mp4`, `audio/mpeg`, `audio/ogg`...) can be opened. */
    fun canOpenContainer(mime: String): Boolean
    /** Starts a player; its results come through [listener]. Opening is asynchronous. */
    fun create(source: PlayerSource, listener: PlayerListener, label: String): MediaPlayer
    /** The app went to the background / came back: players pause. Default does nothing. */
    fun appVisible(v: Boolean) {}
}
