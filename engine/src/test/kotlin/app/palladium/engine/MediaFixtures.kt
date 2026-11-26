package app.palladium.engine

import app.palladium.engine.media.*

/** Small media files made with ffmpeg (src/test/resources/media): fragmented MP4 (H.264 + AAC, 2 fragments), WebM (VP9 + Opus). */
object MediaFixtures {
    fun bytes(name: String): ByteArray = MediaFixtures::class.java.getResourceAsStream("/media/$name")!!.use { it.readBytes() }

    /** Top-level boxes of an MP4: (type, offset, size). */
    fun boxes(d: ByteArray): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>(); var p = 0
        while (p + 8 <= d.size) {
            val s = ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
            out.add(Triple(String(d, p + 4, 4, Charsets.ISO_8859_1), p, s)); p += s
        }
        return out
    }
    /** ftyp + moov. */
    fun mp4Init(d: ByteArray): ByteArray { val b = boxes(d); val end = b.first { it.first == "moov" }.let { it.second + it.third }; return d.copyOfRange(0, end) }
    /** The moof + mdat pairs. */
    fun mp4Segments(d: ByteArray): List<ByteArray> {
        val b = boxes(d); val out = ArrayList<ByteArray>()
        for (i in b.indices) if (b[i].first == "moof") { val m = b[i + 1]; out.add(d.copyOfRange(b[i].second, m.second + m.third)) }
        return out
    }

    class Collector : SegmentParser.Sink {
        var formats: List<TrackFormat> = emptyList(); var duration = 0.0; var inits = 0
        val samples = HashMap<Int, ArrayList<Sample>>()
        override fun tracks(list: List<TrackFormat>, durationSec: Double) { formats = list; duration = durationSec; inits++ }
        override fun sample(trackId: Int, s: Sample) { samples.getOrPut(trackId) { ArrayList() }.add(s) }
    }
}
