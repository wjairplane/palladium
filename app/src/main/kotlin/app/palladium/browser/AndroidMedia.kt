package app.palladium.browser

import android.content.Context
import android.media.MediaCodecList
import app.palladium.engine.media.MediaPlatform
import app.palladium.engine.media.MediaPlayer
import app.palladium.engine.media.PlayerListener
import app.palladium.engine.media.PlayerSource

/**
 * Audio and video on Android (see NOTES-media.md): the engine demuxes and fetches (its own HttpClient, never MediaPlayer's networking); this
 * decodes with MediaCodec and plays with AudioTrack. [CodecPlayer] is one player per element. Pictures come out as Bitmaps that the page's own
 * paint draws ([AndroidGfx.drawImage]), so clipping, scrolling, z-order and zoom are the page's.
 */
class AndroidMediaPlatform(private val context: Context, private val log: (String) -> Unit = {}) : MediaPlatform {
    /** The codec types this device has a decoder for (hardware or software), lower case. */
    private val decoders: Set<String> by lazy {
        val out = HashSet<String>()
        try { for (i in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) if (!i.isEncoder) for (t in i.supportedTypes) out.add(t.lowercase()) } catch (e: Throwable) { log("media: reading the codec list failed: $e") }
        out
    }

    override fun canDecode(codecMime: String): Boolean = codecMime.lowercase() in decoders

    /** What MediaExtractor opens: the containers of web audio and video. */
    override fun canOpenContainer(mime: String): Boolean = mime.lowercase() in CONTAINERS

    override fun create(source: PlayerSource, listener: PlayerListener, label: String): MediaPlayer = CodecPlayer(context, this, source, listener, label, log)

    /** Codec of an Android MIME type, for the log. */
    fun describeDecoders(): String = decoders.filter { it.startsWith("video/") || it.startsWith("audio/") }.sorted().joinToString(" ")

    private companion object {
        val CONTAINERS = setOf("video/mp4", "audio/mp4", "audio/x-m4a", "video/webm", "audio/webm", "video/3gpp", "audio/3gpp", "audio/mpeg", "audio/mp3", "audio/aac", "audio/ogg", "audio/opus",
            "audio/wav", "audio/wave", "audio/x-wav", "audio/flac", "audio/x-flac", "video/x-matroska", "audio/amr")
    }
}
