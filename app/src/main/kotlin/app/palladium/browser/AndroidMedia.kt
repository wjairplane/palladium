package app.palladium.browser

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import app.palladium.engine.media.CodecSpec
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

    /** The device's decoders, as `MediaCodecList` has them. */
    private val decoderInfos: List<MediaCodecInfo> by lazy {
        try { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder } } catch (e: Throwable) { emptyList() }
    }

    private fun capabilities(info: MediaCodecInfo, mime: String): MediaCodecInfo.CodecCapabilities? =
        if (info.supportedTypes.any { it.equals(mime, true) }) try { info.getCapabilitiesForType(mime) } catch (e: Throwable) { null } else null

    /** Decoders of the codec's type whose profile and level lists take what the codec string names (an empty list says nothing, so it passes). */
    private fun matching(c: CodecSpec): List<Pair<MediaCodecInfo, MediaCodecInfo.CodecCapabilities>> =
        decoderInfos.mapNotNull { i -> capabilities(i, c.mime)?.let { caps -> if (takes(caps.profileLevels, c)) i to caps else null } }

    override fun decodes(codec: CodecSpec): Boolean = canDecode(codec.mime) && matching(codec).isNotEmpty()

    override fun canDecodeSize(codec: CodecSpec, width: Int, height: Int, frameRate: Double, bitrate: Long): Boolean = matching(codec).any { (_, caps) ->
        val vc = caps.videoCapabilities ?: return@any true
        try { if (frameRate > 0) vc.areSizeAndRateSupported(width, height, frameRate) else vc.isSizeSupported(width, height) } catch (e: Throwable) { false }
    }

    override fun isHardwareDecoder(codec: CodecSpec): Boolean = matching(codec).any { (i, _) -> i.isHardwareAccelerated }

    /**
     * True if [pl] (a decoder's `profileLevels`) has an entry that takes [c]: a profile the codec string's profile (or colour range, for HDR) needs, with a level
     * at or above the string's. Levels are bit flags that grow with the level, so "at or above" is `>=` on the flag.
     */
    private fun takes(pl: Array<MediaCodecInfo.CodecProfileLevel>, c: CodecSpec): Boolean {
        if (pl.isEmpty()) return true
        val profiles: Set<Int>; val levelFlag: Int
        when (c.family) {
            "avc" -> {
                // High decodes Main and Baseline streams, Main decodes Baseline ones
                profiles = when (c.profile) {
                    66 -> setOf(0x1, 0x10000, 0x2, 0x8, 0x80000); 77 -> setOf(0x2, 0x8, 0x80000); 88 -> setOf(0x4, 0x2, 0x8); 100 -> setOf(0x8, 0x80000)
                    110 -> setOf(0x10); 122 -> setOf(0x20); 244 -> setOf(0x40); else -> return false
                }
                levelFlag = when (c.level) { 9 -> 0x2; 10 -> 0x1; 11 -> 0x4; 12 -> 0x8; 13 -> 0x10; 20 -> 0x20; 21 -> 0x40; 22 -> 0x80; 30 -> 0x100; 31 -> 0x200; 32 -> 0x400
                    40 -> 0x800; 41 -> 0x1000; 42 -> 0x2000; 50 -> 0x4000; 51 -> 0x8000; 52 -> 0x10000; 60 -> 0x20000; 61 -> 0x40000; 62 -> 0x80000; else -> 0 }
            }
            "vp9" -> {
                profiles = when (c.profile) { 0 -> setOf(0x1); 1 -> setOf(0x2); 2 -> setOf(0x4, 0x1000, 0x4000); 3 -> setOf(0x8, 0x2000, 0x8000); else -> return false }
                    .let { if (c.hdr) it.intersect(setOf(0x1000, 0x2000, 0x4000, 0x8000)) else it }
                levelFlag = when (c.level) { 10 -> 0x1; 11 -> 0x2; 20 -> 0x4; 21 -> 0x8; 30 -> 0x10; 31 -> 0x20; 40 -> 0x40; 41 -> 0x80; 50 -> 0x100; 51 -> 0x200; 52 -> 0x400; 60 -> 0x800; 61 -> 0x1000; 62 -> 0x2000; else -> 0 }
            }
            "av1" -> {
                // Main 8-bit, Main 10-bit, and the two HDR 10-bit profiles; nothing else exists on Android
                profiles = when { c.profile != 0 || c.bitDepth > 10 -> return false; c.hdr -> setOf(0x1000, 0x2000); c.bitDepth == 10 -> setOf(0x2, 0x1000, 0x2000); else -> setOf(0x1, 0x2, 0x1000, 0x2000) }
                levelFlag = if (c.level in 0..23) 1 shl c.level else 0
            }
            "hevc" -> {
                profiles = when (c.profile) { 1 -> setOf(0x1, 0x2, 0x1000, 0x2000); 2 -> setOf(0x2, 0x1000, 0x2000); 3 -> setOf(0x4); else -> return false }
                val k = listOf(30, 60, 63, 90, 93, 120, 123, 150, 153, 156, 180, 183, 186).indexOf(c.level)
                levelFlag = if (k < 0) 0 else 1 shl (2 * k + if (c.highTier) 1 else 0)
            }
            else -> return true
        }
        if (profiles.isEmpty()) return false
        return pl.any { it.profile in profiles && (!c.levelKnown || levelFlag == 0 || it.level >= levelFlag) }
    }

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
