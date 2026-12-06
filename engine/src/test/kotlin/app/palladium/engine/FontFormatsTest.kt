package app.palladium.engine

import app.palladium.engine.font.*
import kotlin.test.*

/**
 * Decoders against the reference ones: `*.ref.ttf` is what Google's woff2 decoder (wawoff2, the emscripten build of the reference
 * implementation) produces from the `.woff2` next to it; `.ft.*` files were written by fontTools. Fonts are subsets of DejaVu (free
 * license) and Inter (OFL, the variable one as served by Google Fonts).
 */
class FontFormatsTest {
    private fun res(n: String) = FontFormatsTest::class.java.getResourceAsStream("/fonts/$n")!!.readBytes()

    private fun tables(sfnt: ByteArray): Map<String, ByteArray> {
        val f = Sfnt.parse(sfnt)
        return f.tags.associate { tagString(it) to sfnt.copyOfRange(f.tableOffset(it), f.tableOffset(it) + f.tableLength(it)) }
    }
    private fun assertSameTables(expected: ByteArray, actual: ByteArray, what: String, skip: Set<String> = emptySet()) {
        val e = tables(expected); val a = tables(actual)
        assertEquals(e.keys, a.keys, "$what: table set")
        for ((k, v) in e) if (k !in skip) assertContentEquals(v, a[k], "$what: table $k")
    }

    @Test fun woff2MatchesTheReferenceDecoderByteForByte() {
        for ((w, ref) in listOf("dejavu-sub.g.woff2" to "dejavu-sub.g.ref.ttf", "dejavu-serif-bold-sub.g.woff2" to "dejavu-serif-bold-sub.g.ref.ttf",
            "inter-bold-sub.g.woff2" to "inter-bold-sub.g.ref.ttf", "inter-var-latin.woff2" to "inter-var-latin.gf.ref.ttf")) {
            val ours = FontFormats.toSfnt(res(w)); val expected = res(ref)
            assertSameTables(expected, ours, w)
            // the whole file: same tables in the same order with the same checksums, so the same bytes
            assertContentEquals(expected, ours, "$w: whole file")
        }
    }

    @Test fun woffAndFontToolsWoff2KeepEveryTable() {
        val ttf = res("dejavu-sub.ttf")
        assertSameTables(ttf, FontFormats.toSfnt(res("dejavu-sub.ft.woff")), "woff", skip = setOf("head"))
        fun headWithoutAdjustment(f: ByteArray): List<Byte> { val t = tables(f)["head"]!!.copyOf(); for (i in 8..11) t[i] = 0; for (i in 28..35) t[i] = 0; return t.toList() }
        assertEquals(headWithoutAdjustment(ttf), headWithoutAdjustment(FontFormats.toSfnt(res("dejavu-sub.ft.woff"))))
        // fontTools' woff2 transforms glyf/loca only; glyphs are written normalized (so glyf may differ from the original's encoding): everything else is identical
        val viaFt = FontFormats.toSfnt(res("dejavu-sub.ft.woff2"))
        assertSameTables(ttf, viaFt, "fontTools woff2", skip = setOf("glyf", "loca", "head"))
        assertEquals(glyphs(ttf), glyphs(viaFt))
    }

    /** Every glyph as text: contours, points (x, y, on-curve), instructions and composite records, independent of how the flags were packed. */
    private fun glyphs(sfnt: ByteArray): List<String> {
        val f = Sfnt.parse(sfnt); val d = sfnt
        val glyf = f.tableOffset(Sfnt.GLYF); val loca = f.tableOffset(Sfnt.LOCA); val long = d.i16At(f.tableOffset(Sfnt.HEAD) + 50) == 1
        fun off(i: Int) = if (long) d.u32At(loca + i * 4).toInt() else d.u16At(loca + i * 2) * 2
        return (0 until f.numGlyphs).map { g ->
            val s = glyf + off(g); val e = glyf + off(g + 1)
            if (s == e) return@map "empty"
            val r = ByteReader(d, s, e); val nc = r.i16(); val box = listOf(r.i16(), r.i16(), r.i16(), r.i16())
            if (nc < 0) "composite $box ${d.copyOfRange(r.pos, e).toList().dropLastWhile { it == 0.toByte() }}"
            else {
                val ends = (0 until nc).map { r.u16() }; val il = r.u16(); val instr = r.bytes(il).toList(); val n = if (nc == 0) 0 else ends.last() + 1
                val flags = ArrayList<Int>()
                while (flags.size < n) { val fl = r.u8(); flags.add(fl); if (fl and 8 != 0) { val c = r.u8(); repeat(c) { flags.add(fl) } } }
                var x = 0; val xs = flags.map { fl -> x += if (fl and 2 != 0) (if (fl and 16 != 0) r.u8() else -r.u8()) else if (fl and 16 != 0) 0 else r.i16(); x }
                var y = 0; val ys = flags.map { fl -> y += if (fl and 4 != 0) (if (fl and 32 != 0) r.u8() else -r.u8()) else if (fl and 32 != 0) 0 else r.i16(); y }
                "simple $box $ends $instr ${(0 until n).map { Triple(xs[it], ys[it], flags[it] and 1) }}"
            }
        }
    }

    /** FONT_CORPUS: a directory of `x.woff2` with the reference decoder's `x.ref.ttf` (wawoff2), many real fonts (see NOTES-fonts.md). */
    @Test fun corpusAgainstReference() {
        val dir = System.getenv("FONT_CORPUS")?.let { java.io.File(it) } ?: return
        var n = 0
        for (f in dir.listFiles()!!.filter { it.name.endsWith(".woff2") }.sortedBy { it.name }) {
            val ref = java.io.File(dir, f.name.replace(".woff2", ".ref.ttf"))
            if (!ref.exists()) continue
            assertContentEquals(ref.readBytes(), FontFormats.toSfnt(f.readBytes()), f.name)
            Sfnt.parse(ref.readBytes()).coverage; n++
        }
        println("font corpus: $n fonts identical to the reference decoder")
    }

    @Test fun sfntInfo() {
        val f = FontFormats.load(res("dejavu-sub.g.woff2"))
        assertTrue(f.covers('A'.code)); assertTrue(f.covers(0xE9)); assertFalse(f.covers(0x4E2D)); assertFalse(f.isCff)
        assertEquals(2048, f.unitsPerEm); assertEquals("DejaVu Sans", f.name(1))
        val inter = FontFormats.load(res("inter-bold-sub.g.woff2"))
        assertTrue(inter.isCff); assertEquals(700, inter.weightClass)
        val v = FontFormats.load(res("inter-var-latin.woff2"))
        assertTrue(v.isVariable); val w = v.axes.single { it.tag == "wght" }
        assertEquals(100.0, w.min); assertEquals(900.0, w.max)
        assertTrue(v.covers('e'.code)); assertFalse(v.covers(0x430))
    }

    @Test fun malformedFontsOnlyThrowFontException() {
        val rnd = java.util.Random(11)
        for (name in listOf("dejavu-sub.ft.woff", "dejavu-sub.g.woff2", "inter-bold-sub.g.woff2", "dejavu-sub.ttf")) {
            val good = res(name)
            // truncations
            var cut = 0
            while (cut < good.size) { try { FontFormats.load(good.copyOf(cut)) } catch (e: FontException) {}; cut += if (cut < 400) 1 else 97 }
            // corruptions: flipped bytes, in the header and directory (dense) and anywhere
            for (i in 0 until 600) {
                val b = good.copyOf()
                repeat(1 + rnd.nextInt(3)) { b[if (i % 2 == 0) rnd.nextInt(minOf(b.size, 200)) else rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
                try { FontFormats.load(b) } catch (e: FontException) {}
            }
        }
        for (i in 0 until 300) { val b = ByteArray(12 + rnd.nextInt(300)); rnd.nextBytes(b); try { FontFormats.load(b) } catch (e: FontException) {} }
        for (sig in listOf("wOF2", "wOFF", "OTTO")) for (i in 0 until 100) { val b = ByteArray(60 + rnd.nextInt(200)); rnd.nextBytes(b); sig.forEachIndexed { k, c -> b[k] = c.code.toByte() }; try { FontFormats.load(b) } catch (e: FontException) {} }
    }

    @Test fun limitsAreEnforced() {
        assertFailsWith<FontException> { FontFormats.toSfnt(ByteArray(FontFormats.MAX_FILE_BYTES + 1)) }
        assertFailsWith<FontException> { FontFormats.toSfnt(byteArrayOf(0x74, 0x74, 0x63, 0x66, 0, 1, 0, 0, 0, 0, 0, 1)) }   // collection
        // a WOFF2 whose declared sizes are huge
        val b = res("dejavu-sub.g.woff2").copyOf(); b[16] = 0x7F   // numTables stays; totalSfntSize irrelevant: corrupt compressed size instead
        b[20] = 0x7F
        assertFailsWith<FontException> { FontFormats.toSfnt(b) }
    }
}
