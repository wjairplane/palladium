package app.palladium.desktop

import app.palladium.engine.media.HttpRangeSource
import app.palladium.engine.net.HttpClient

/** Reads a media file front to back through [HttpRangeSource] (what the player's progressive path does) and prints the throughput. Usage: RangeBench <url> [runs] */
object RangeBench {
    @JvmStatic fun main(args: Array<String>) {
        val url = args[0]; val runs = args.getOrNull(1)?.toInt() ?: 3
        val http = HttpClient()
        repeat(runs) { run ->
            val t0 = System.nanoTime()
            val s = HttpRangeSource.open(http, url, null)
            val tFirst = (System.nanoTime() - t0) / 1_000_000
            var pos = 0L; val buf = ByteArray(65536)
            s.prefetch(0, s.size)
            while (true) { val n = s.read(pos, buf, 0, buf.size); if (n < 0) break; pos += n }
            val ms = (System.nanoTime() - t0) / 1_000_000
            println("run ${run + 1}: ${pos / 1024} KB in $ms ms (first block after $tFirst ms) = ${"%.2f".format(pos / 1048576.0 / (ms / 1000.0))} MB/s; ${s.describe()}")
            s.close()
        }
    }
}
