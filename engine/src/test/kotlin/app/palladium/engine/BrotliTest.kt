package app.palladium.engine

import app.palladium.engine.font.*
import java.io.File
import kotlin.test.*

/**
 * Vectors made with Node 22's `zlib.brotliCompressSync` (qualities 0-11, windows 2^10-2^22; text that hits the static dictionary and its
 * transforms, random data, zeros, UTF-8, mixed). The small ones are test resources; set BROTLI_VECTORS to a directory of `name.br` +
 * `name.raw` pairs (see NOTES-fonts.md) to run the whole set.
 */
class BrotliTest {
    private fun res(n: String) = BrotliTest::class.java.getResourceAsStream("/brotli/$n")!!.readBytes()

    @Test fun resourceVectors() {
        val names = String(res("manifest.txt")).lines().filter { it.isNotBlank() }
        assertTrue(names.size >= 10)
        for (n in names) {
            val raw = res(n.substringBefore("-q") + ".raw")
            assertContentEquals(raw, Brotli.decode(res("$n.br")), n)
        }
    }

    @Test fun bulkVectors() {
        val dir = System.getenv("BROTLI_VECTORS")?.let { File(it) } ?: return
        var n = 0
        for (f in dir.listFiles()!!.filter { it.name.endsWith(".br") }.sortedBy { it.name }) {
            val raw = File(dir, f.name.substringBefore("-q") + ".raw").readBytes()
            assertContentEquals(raw, Brotli.decode(f.readBytes(), maxOutput = 8 shl 20), f.name); n++
        }
        println("brotli bulk vectors: $n")
    }

    @Test fun malformedInputNeverCrashes() {
        val good = res("text1k-q11-w16.br")
        val rnd = java.util.Random(7)
        var failures = 0
        for (cut in 0 until good.size step 7) try { Brotli.decode(good.copyOf(cut)); } catch (e: BrotliException) { failures++ }
        assertTrue(failures > 0)
        for (i in 0 until 400) {
            val b = good.copyOf(); repeat(1 + rnd.nextInt(4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
            try { Brotli.decode(b, maxOutput = 1 shl 20) } catch (e: BrotliException) {}
        }
        for (i in 0 until 300) { val b = ByteArray(1 + rnd.nextInt(64)); rnd.nextBytes(b); try { Brotli.decode(b, maxOutput = 1 shl 20) } catch (e: BrotliException) {} }
    }

    @Test fun outputIsCapped() {
        val bomb = res("zeros-q11-w16.br")
        assertEquals(70000, Brotli.decode(bomb).size)
        assertFailsWith<BrotliException> { Brotli.decode(bomb, maxOutput = 1000) }
    }
}
