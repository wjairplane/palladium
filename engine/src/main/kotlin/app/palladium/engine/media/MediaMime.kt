package app.palladium.engine.media

/**
 * A `type` string such as `video/mp4; codecs="avc1.64001f, mp4a.40.2"`. [codecs] is null when the string has no `codecs` parameter, empty when
 * it is malformed (unbalanced quote, empty list entry): Chromium refuses both kinds of malformed list. Other parameters (`width`, `framerate`...)
 * are ignored, as Chromium's `isTypeSupported` and `canPlayType` ignore them (checked against Chromium 153: `width=99999` still answers true;
 * sizes and rates are what `navigator.mediaCapabilities.decodingInfo` asks the decoders).
 */
class MediaType(val mime: String, val codecs: List<String>, val malformed: Boolean = false, val hasCodecs: Boolean = codecs.isNotEmpty()) {
    companion object {
        fun parse(s: String): MediaType? {
            val t = s.trim()
            if (t.isEmpty()) return null
            val main = t.substringBefore(';').trim().lowercase()
            if (!main.matches(Regex("[a-z0-9.+-]+/[a-z0-9.+-]+"))) return null
            var codecs = emptyList<String>(); var has = false; var bad = false
            for (p in t.substringAfter(';', "").split(';')) {
                val k = p.substringBefore('=').trim().lowercase()
                if (k == "codecs" && !has) {
                    has = true
                    var v = p.substringAfter('=', "").trim()
                    if (v.startsWith('"')) { if (v.length < 2 || !v.endsWith('"')) bad = true else v = v.substring(1, v.length - 1) }
                    else if (v.contains('"') || v.contains('\'')) bad = true
                    val parts = v.split(',').map { it.trim() }
                    if (v.isBlank() || parts.any { it.isEmpty() }) bad = true
                    codecs = parts.filter { it.isNotEmpty() }
                }
            }
            return MediaType(main, codecs, bad, has)
        }
    }
}

/**
 * One codec of a `codecs=` list, read the way Chromium's codec-string parsers read it. [mime] is the platform MIME type (`video/avc`...), [family] one of
 * `avc hevc vp8 vp9 av1 aac mp3 opus vorbis flac`. [profile] and [level] are in the codec's own numbers (H.264 `profile_idc` / `level_idc`, VP9 profile 0-3 / level
 * 10-62, AV1 profile 0-2 / `seq_level_idx`, HEVC `general_profile_idc` / `level_idc`, AAC audio object type), -1 when the string does not say; [levelKnown] is false
 * for a level number the standard has no entry for (Chromium then answers "maybe" to `canPlayType`). [highTier] is HEVC/AV1's high tier, [bitDepth] 8, 10 or 12,
 * [hdr] a PQ or HLG transfer function.
 */
class CodecSpec(val mime: String, val family: String, val profile: Int = -1, val level: Int = -1, val levelKnown: Boolean = true, val highTier: Boolean = false, val bitDepth: Int = 8, val hdr: Boolean = false) {
    val isVideo get() = family == "avc" || family == "hevc" || family == "vp8" || family == "vp9" || family == "av1"

    companion object {
        private val AVC_PROFILES = setOf(66, 77, 88, 100, 110, 118, 122, 128, 244)
        private val AVC_LEVELS = setOf(9, 10, 11, 12, 13, 20, 21, 22, 30, 31, 32, 40, 41, 42, 50, 51, 52, 60, 61, 62)
        private val VP9_LEVELS = setOf(10, 11, 20, 21, 30, 31, 40, 41, 50, 51, 52, 60, 61, 62)
        private val HEVC_LEVELS = setOf(30, 60, 63, 90, 93, 120, 123, 150, 153, 156, 180, 183, 186)
        // the colour fields of `vp09...` and `av01...` (ISO 23091-2 code points Chromium accepts)
        private fun primariesOk(v: Int) = v == 1 || v == 2 || v in 4..12 || v == 22
        private fun transferOk(v: Int) = v == 1 || v == 2 || v in 4..18
        private fun matrixOk(v: Int) = v == 0 || v == 1 || v == 2 || v in 4..13
        private fun dec(s: String): Int? = if (s.isNotEmpty() && s.all { it in '0'..'9' }) s.toInt() else null

        /** The codec of [c] (case as the page wrote it), or null if Chromium would call the string malformed or unknown. */
        fun parse(c: String): CodecSpec? {
            val f = c.split('.')
            val head = f[0]
            when (head) {
                "avc1", "avc3" -> {
                    if (f.size != 2 || f[1].length != 6 || !f[1].all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    val v = f[1]; val profile = v.substring(0, 2).toInt(16); val constraints = v.substring(2, 4).toInt(16); val level = v.substring(4, 6).toInt(16)
                    if (profile !in AVC_PROFILES || constraints and 3 != 0) return null
                    return CodecSpec("video/avc", "avc", profile, level, level in AVC_LEVELS, bitDepth = if (profile >= 110) 10 else 8)
                }
                "hev1", "hvc1" -> {
                    // hvc1.<space+profile>.<compat flags>.<L|H><level>.<constraint bytes...>
                    if (f.size < 4) return null
                    val prof = dec(if (f[1].isNotEmpty() && f[1][0] in "ABC") f[1].substring(1) else f[1]) ?: return null
                    if (f[2].isEmpty() || !f[2].all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    val tier = f[3].firstOrNull() ?: return null
                    if (tier != 'L' && tier != 'H') return null
                    val level = dec(f[3].substring(1)) ?: return null
                    for (i in 4 until f.size) if (f[i].isEmpty() || f[i].length > 2 || !f[i].all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    if (prof !in 1..11) return null
                    return CodecSpec("video/hevc", "hevc", prof, level, level in HEVC_LEVELS, tier == 'H', bitDepth = if (prof == 2) 10 else 8)
                }
                "vp08" -> return null
                "vp09" -> {
                    if (f.size != 4 && f.size != 8 && f.size != 9) return null
                    val prof = dec(f[1]) ?: return null; val level = dec(f[2]) ?: return null; val depth = dec(f[3]) ?: return null
                    if (prof !in 0..3 || level !in VP9_LEVELS || depth != 8 && depth != 10 && depth != 12) return null
                    var hdr = false
                    if (f.size >= 8) {
                        val chroma = dec(f[4]) ?: return null; val cp = dec(f[5]) ?: return null; val tc = dec(f[6]) ?: return null; val mc = dec(f[7]) ?: return null
                        if (chroma !in 0..3 || !primariesOk(cp) || !transferOk(tc) || !matrixOk(mc)) return null
                        if (f.size == 9) { val full = dec(f[8]) ?: return null; if (full !in 0..1) return null }
                        hdr = tc == 16 || tc == 18
                    }
                    return CodecSpec("video/x-vnd.on2.vp9", "vp9", prof, level, true, false, depth, hdr)
                }
                "vp9" -> return if (f.size == 1) CodecSpec("video/x-vnd.on2.vp9", "vp9", 0) else null
                "vp8" -> return if (f.size == 1) CodecSpec("video/x-vnd.on2.vp8", "vp8") else null
                "av01" -> {
                    if (f.size != 4 && f.size != 6 && f.size != 9 && f.size != 10) return null
                    val prof = dec(f[1]) ?: return null
                    val lt = f[2]; if (lt.length != 3 || lt[2] != 'M' && lt[2] != 'H') return null
                    val level = dec(lt.substring(0, 2)) ?: return null
                    val depth = if (f[3].length == 2) dec(f[3]) ?: return null else return null
                    if (prof !in 0..2 || level > 31 || depth != 8 && depth != 10 && depth != 12) return null
                    var hdr = false
                    if (f.size >= 6) {
                        val mono = dec(f[4]) ?: return null; if (mono !in 0..1) return null
                        if (f[5].length != 3 || f[5].any { it !in '0'..'1' }) return null
                    }
                    if (f.size >= 9) {
                        for (i in 6..8) if (f[i].length != 2) return null
                        val cp = dec(f[6]) ?: return null; val tc = dec(f[7]) ?: return null; val mc = dec(f[8]) ?: return null
                        if (!primariesOk(cp) || !transferOk(tc) || !matrixOk(mc)) return null
                        if (f.size == 10) { val full = dec(f[9]) ?: return null; if (full !in 0..1) return null }
                        hdr = tc == 16 || tc == 18
                    }
                    return CodecSpec("video/av01", "av1", prof, level, level <= 23, lt[2] == 'H', depth, hdr)
                }
                "mp4a" -> {
                    if (f.size == 2 && f[1].lowercase().let { it == "69" || it == "6b" }) return CodecSpec("audio/mpeg", "mp3")
                    if (f.size == 2 && f[1] == "67") return CodecSpec("audio/mp4a-latm", "aac", 2)
                    if (f.size != 3 || f[1] != "40") return null
                    val aot = dec(f[2]) ?: return null
                    if (aot != 2 && aot != 5 && aot != 29) return null
                    return CodecSpec("audio/mp4a-latm", "aac", aot)
                }
                "mp3" -> return if (f.size == 1) CodecSpec("audio/mpeg", "mp3") else null
            }
            if (f.size == 1) when (c.lowercase()) {
                "opus" -> return CodecSpec("audio/opus", "opus")
                "vorbis" -> return if (c == "vorbis") CodecSpec("audio/vorbis", "vorbis") else null
                "flac" -> return CodecSpec("audio/flac", "flac")
            }
            return null
        }
    }
}

/** What the engine can do with a type on this device: the answers of `canPlayType`, `MediaSource.isTypeSupported` and `navigator.mediaCapabilities`. */
class MediaSupport(private val platform: MediaPlatform?) {
    private val progressive = setOf("video/mp4", "audio/mp4", "video/webm", "audio/webm", "video/3gpp", "audio/mpeg", "audio/mp3", "audio/aac", "audio/x-m4a", "audio/ogg", "video/ogg", "application/ogg", "audio/wav", "audio/wave", "audio/x-wav", "audio/flac", "audio/x-flac")
    /** The containers our own demuxers read for MediaSource, and the codec families each can carry here. */
    private val stream = mapOf(
        "video/mp4" to setOf("avc", "hevc", "vp9", "av1", "aac", "opus"), "audio/mp4" to setOf("aac", "opus"),
        "video/webm" to setOf("vp8", "vp9", "av1", "opus", "vorbis"), "audio/webm" to setOf("opus", "vorbis"))

    /** The platform's MIME type of a codec string from `codecs=`, or null if it is not one we know. */
    fun codecMime(c: String): String? = CodecSpec.parse(c)?.mime

    /** The codecs of [t] if every one is well formed, else null. */
    private fun specs(t: MediaType): List<CodecSpec>? = if (t.malformed) null else t.codecs.map { CodecSpec.parse(it) ?: return null }

    private fun decodes(c: CodecSpec): Boolean = platform?.decodes(c) == true

    /** `canPlayType`: "", "maybe" or "probably". */
    fun canPlayType(type: String): String {
        val p = platform ?: return ""
        val t = MediaType.parse(type) ?: return ""
        val mime = if (t.mime == "audio/x-mp3") "audio/mpeg" else t.mime
        if (mime !in progressive && !p.canOpenContainer(mime)) return ""
        if (!p.canOpenContainer(mime)) return ""
        if (!t.hasCodecs) return "maybe"
        val specs = specs(t) ?: return ""
        if (!specs.all { decodes(it) }) return ""
        // a level the standard has no entry for: the codec is right but nothing is promised (Chromium says "maybe")
        return if (specs.all { it.levelKnown }) "probably" else "maybe"
    }

    /**
     * `MediaSource.isTypeSupported`, as Chromium answers it: a container we demux, a `codecs` list that names only well-formed codecs this container
     * carries, each with a decoder on this device that has the profile and level the string names. A type with no codecs is refused (Chromium wants them
     * for MSE); extra parameters are ignored (see [MediaType]).
     */
    fun isTypeSupported(type: String): Boolean {
        platform ?: return false
        val t = MediaType.parse(type) ?: return false
        val carried = stream[t.mime] ?: return false
        if (!t.hasCodecs) return false
        val specs = specs(t) ?: return false
        return specs.all { it.family in carried && decodes(it) }
    }

    /** The answer of `navigator.mediaCapabilities.decodingInfo` for one stream: [supported], [smooth] and [powerEfficient]. */
    class Decoding(val supported: Boolean, val smooth: Boolean, val powerEfficient: Boolean)

    /**
     * [type] is the configuration's `contentType` ([mse]: `type: "media-source"`, else `file`), the size, rate and bitrate those of a video configuration
     * (0 when absent). Supported needs everything [isTypeSupported] (MSE) or [canPlayType] (file) needs plus a decoder that takes that size, rate and bitrate;
     * smooth is the same (a decoder that accepts the size and rate keeps up); power efficient says the decoder is hardware.
     */
    fun decodingInfo(type: String, mse: Boolean, width: Int, height: Int, frameRate: Double, bitrate: Long): Decoding {
        val none = Decoding(false, false, false)
        val p = platform ?: return none
        val t = MediaType.parse(type) ?: return none
        if (mse) { if (!isTypeSupported(type)) return none } else if (canPlayType(type).isEmpty() || !t.hasCodecs) return none
        val specs = specs(t) ?: return none
        var hardware = true; var ok = true
        for (c in specs) {
            if (c.isVideo) { if (!p.canDecodeSize(c, width, height, frameRate, bitrate)) ok = false; if (!p.isHardwareDecoder(c)) hardware = false }
            else if (!p.isHardwareDecoder(c)) hardware = false
        }
        return if (ok) Decoding(true, true, hardware) else none
    }
}
