package app.palladium.engine.media

/** A `type` string such as `video/mp4; codecs="avc1.64001f, mp4a.40.2"`. */
class MediaType(val mime: String, val codecs: List<String>) {
    companion object {
        fun parse(s: String): MediaType? {
            val t = s.trim()
            if (t.isEmpty()) return null
            val main = t.substringBefore(';').trim().lowercase()
            if (!main.matches(Regex("[a-z0-9.+-]+/[a-z0-9.+-]+"))) return null
            var codecs = emptyList<String>()
            for (p in t.substringAfter(';', "").split(';')) {
                val k = p.substringBefore('=').trim().lowercase()
                if (k == "codecs") codecs = p.substringAfter('=', "").trim().trim('"', '\'').split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
            return MediaType(main, codecs)
        }
    }
}

/** What the engine can do with a type on this device: the answers of `canPlayType` and `MediaSource.isTypeSupported`. */
class MediaSupport(private val platform: MediaPlatform?) {
    private val progressive = setOf("video/mp4", "audio/mp4", "video/webm", "audio/webm", "video/3gpp", "audio/mpeg", "audio/mp3", "audio/aac", "audio/x-m4a", "audio/ogg", "video/ogg", "application/ogg", "audio/wav", "audio/wave", "audio/x-wav", "audio/flac", "audio/x-flac", "video/x-matroska", "audio/amr", "audio/3gpp", "audio/opus")
    /** The containers our own demuxers read for MediaSource. */
    private val stream = setOf("video/mp4", "audio/mp4", "video/webm", "audio/webm")

    /** The platform's MIME type of a codec string from `codecs=`, or null if it is not one we know. */
    fun codecMime(c: String): String? {
        val l = c.lowercase()
        return when {
            l.startsWith("avc1") || l.startsWith("avc3") -> "video/avc"
            l.startsWith("hvc1") || l.startsWith("hev1") -> "video/hevc"
            l.startsWith("vp09") || l == "vp9" || l == "vp9.0" -> "video/x-vnd.on2.vp9"
            l.startsWith("vp08") || l == "vp8" || l == "vp8.0" -> "video/x-vnd.on2.vp8"
            l.startsWith("av01") -> "video/av01"
            l == "mp4a.6b" || l == "mp4a.69" || l == "mp3" -> "audio/mpeg"
            l.startsWith("mp4a.40") || l == "mp4a" -> "audio/mp4a-latm"
            l == "opus" -> "audio/opus"
            l == "vorbis" -> "audio/vorbis"
            l == "flac" -> "audio/flac"
            l == "ac-3" || l == "ec-3" -> null
            l.startsWith("theora") -> null
            else -> null
        }
    }

    private fun codecsOk(t: MediaType): Boolean = t.codecs.all { c -> codecMime(c)?.let { platform?.canDecode(it) == true } == true }

    /** `canPlayType`: "", "maybe" or "probably". */
    fun canPlayType(type: String): String {
        val p = platform ?: return ""
        val t = MediaType.parse(type) ?: return ""
        val mime = if (t.mime == "audio/x-mp3") "audio/mpeg" else t.mime
        if (mime !in progressive && !p.canOpenContainer(mime)) return ""
        if (!p.canOpenContainer(mime)) return ""
        if (t.codecs.isEmpty()) return "maybe"
        return if (codecsOk(t)) "probably" else ""
    }

    /** `MediaSource.isTypeSupported`: needs a container we demux and (when named) codecs the device decodes. */
    fun isTypeSupported(type: String): Boolean {
        val p = platform ?: return false
        val t = MediaType.parse(type) ?: return false
        if (t.mime !in stream) return false
        if (t.codecs.isEmpty()) return true
        if (!codecsOk(t)) return false
        val webm = t.mime.endsWith("/webm")
        // a codec the container does not carry (AAC in WebM, VP9 in MP4 is fine) is refused
        for (c in t.codecs) { val m = codecMime(c) ?: return false; if (webm && (m == "audio/mp4a-latm" || m == "video/avc" || m == "video/hevc")) return false }
        return true
    }
}
