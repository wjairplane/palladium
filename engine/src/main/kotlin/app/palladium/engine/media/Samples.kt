package app.palladium.engine.media

/** What a track carries and how a decoder must be set up for it. Built by the demuxers from the init segment. */
class TrackFormat(
    val trackId: Int,
    val video: Boolean,
    /** The platform's MIME type of the codec (`video/avc`, `audio/mp4a-latm`, `video/x-vnd.on2.vp9`, `audio/opus`...). */
    val codecMime: String,
    /** The codec string a page would write (`avc1.64001f`), or a short name when the container does not say. */
    val codecString: String = "",
    val width: Int = 0, val height: Int = 0,
    val sampleRate: Int = 0, val channels: Int = 0,
    /** csd-0, csd-1...: parameter sets (Annex B with start codes), AudioSpecificConfig, OpusHead + delays... */
    val csd: List<ByteArray> = emptyList(),
    /** Samples of this track carry NAL units with a length prefix that the demuxer already turned into start codes. */
    val annexB: Boolean = false,
)

/** One coded frame. Times in microseconds on the media timeline (after the SourceBuffer's timestampOffset). */
class Sample(val ptsUs: Long, val dtsUs: Long, var durUs: Long, val key: Boolean, val data: ByteArray) {
    val endUs: Long get() = ptsUs + durUs
    fun shifted(byUs: Long) = if (byUs == 0L) this else Sample(ptsUs + byUs, dtsUs + byUs, durUs, key, data)
}

class DemuxError(msg: String) : Exception(msg)

/** Incremental parser of one container's byte stream as MediaSource buffers receive it. */
interface SegmentParser {
    /** Takes the next bytes of the stream; calls [Sink] for what is complete. Throws [DemuxError] for data that is not this container. */
    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size - off)
    /** Drops a partly received segment (`SourceBuffer.abort()`); the init segment's knowledge stays. */
    fun resetSegment()
    interface Sink {
        fun tracks(list: List<TrackFormat>, durationSec: Double)
        fun sample(trackId: Int, s: Sample)
    }
}
