package app.palladium.engine.font

import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** One table of a font being assembled: [length] bytes of [bytes] from [offset]. */
class TableData(val tag: Int, val bytes: ByteArray, val offset: Int = 0, val length: Int = bytes.size)

/** Writes plain sfnt bytes: directory sorted by tag, tables padded to 4 bytes, table checksums and head.checkSumAdjustment computed. */
object SfntWriter {
    /** [tables] are placed in the order given ([layoutAsGiven], as the WOFF2 reference decoder does) or by tag; the directory is always sorted by tag. */
    fun write(flavor: Int, tables: List<TableData>, layoutAsGiven: Boolean = false): ByteArray {
        val ts = if (layoutAsGiven) tables else tables.sortedWith { a, b -> Integer.compareUnsigned(a.tag, b.tag) }
        val dirOrder = ts.indices.sortedWith { a, b -> Integer.compareUnsigned(ts[a].tag, ts[b].tag) }
        val n = ts.size
        var size = 12L + n * 16
        for (t in ts) size += (t.length + 3L) and 3L.inv()
        if (size > FontFormats.MAX_SFNT_BYTES) throw FontException("font too large")
        val out = ByteArray(size.toInt())
        fun put32(o: Int, v: Int) { out[o] = (v ushr 24).toByte(); out[o + 1] = (v ushr 16).toByte(); out[o + 2] = (v ushr 8).toByte(); out[o + 3] = v.toByte() }
        fun put16(o: Int, v: Int) { out[o] = (v ushr 8).toByte(); out[o + 1] = v.toByte() }
        put32(0, flavor); put16(4, n)
        var sel = 0; while ((1 shl (sel + 1)) <= n) sel++
        put16(6, (1 shl sel) * 16); put16(8, sel); put16(10, n * 16 - (1 shl sel) * 16)
        var pos = 12 + n * 16; var headAt = -1
        for ((i, t) in ts.withIndex()) {
            val e = 12 + dirOrder.indexOf(i) * 16
            System.arraycopy(t.bytes, t.offset, out, pos, t.length)
            if (t.tag == Sfnt.HEAD && t.length >= 12) { headAt = pos; put32(pos + 8, 0) }
            put32(e, t.tag); put32(e + 4, checksum(out, pos, t.length)); put32(e + 8, pos); put32(e + 12, t.length)
            pos += (t.length + 3) and 3.inv()
        }
        if (headAt >= 0) put32(headAt + 8, (0xB1B0AFBAL - checksum(out, 0, out.size)).toInt())
        return out
    }
    fun checksum(d: ByteArray, off: Int, len: Int): Int {
        var sum = 0; var i = 0
        while (i + 4 <= len) { sum += ((d[off + i].toInt() and 0xFF) shl 24) or ((d[off + i + 1].toInt() and 0xFF) shl 16) or ((d[off + i + 2].toInt() and 0xFF) shl 8) or (d[off + i + 3].toInt() and 0xFF); i += 4 }
        if (i < len) { var v = 0; var sh = 24; while (i < len) { v = v or ((d[off + i].toInt() and 0xFF) shl sh); sh -= 8; i++ }; sum += v }
        return sum
    }
}

/** TTF/OTF, WOFF and WOFF2 to plain sfnt bytes, in pure JVM code so that every platform shares it. Untrusted input: sizes are capped, nothing throws but [FontException]. */
object FontFormats {
    /** Largest font file accepted over the network (compressed or not). */
    const val MAX_FILE_BYTES = 8 shl 20
    /** Largest sfnt a decoded font may become. */
    const val MAX_SFNT_BYTES = 24 shl 20
    const val MAX_TABLE_BYTES = 20 shl 20

    /** Sniffs the container by its signature and returns validated... sfnt bytes (call [Sfnt.parse] to validate). */
    fun toSfnt(bytes: ByteArray): ByteArray {
        if (bytes.size < 12) throw FontException("too short")
        if (bytes.size > MAX_FILE_BYTES) throw FontException("file too large")
        return try {
            when (bytes.u32At(0).toInt()) {
                0x774F4646 -> Woff.decode(bytes)                  // wOFF
                0x774F4632 -> Woff2.decode(bytes)                 // wOF2
                0x00010000, 0x4F54544F, 0x74727565 -> bytes       // TrueType, OTTO, true
                0x74746366 -> throw FontException("font collections are not supported")
                else -> throw FontException("unknown font signature")
            }
        } catch (e: FontException) { throw e }
        catch (e: BrotliException) { throw FontException("brotli: ${e.message}") }
        catch (e: RuntimeException) { throw FontException("malformed font: ${e.javaClass.simpleName}") }   // IndexOutOfBounds etc.: a bug guard, never a crash
        catch (e: OutOfMemoryError) { throw FontException("out of memory decoding font") }
    }

    /** Decodes and validates in one go. */
    fun load(bytes: ByteArray): Sfnt = Sfnt.parse(toSfnt(bytes))
}

/** WOFF 1.0: the sfnt tables, each zlib-compressed when that is smaller. */
object Woff {
    fun decode(b: ByteArray): ByteArray {
        val r = ByteReader(b)
        r.skip(4); val flavor = r.i32(); val length = r.u32(); val n = r.u16(); r.skip(2); val totalSfnt = r.u32()
        if (length > b.size) throw FontException("woff length beyond the data")
        if (n == 0 || n > Sfnt.MAX_TABLES) throw FontException("bad woff table count")
        if (totalSfnt > FontFormats.MAX_SFNT_BYTES) throw FontException("woff too large")
        r.pos = 44
        val tables = ArrayList<TableData>(n)
        var total = 0L; var prev = Int.MIN_VALUE
        for (i in 0 until n) {
            val tag = r.i32(); val off = r.u32(); val comp = r.u32(); val orig = r.u32(); r.skip(4)
            if (i > 0 && Integer.compareUnsigned(tag, prev) <= 0) throw FontException("woff directory not sorted")
            prev = tag
            if (off + comp > b.size || off < 44 + n * 20L) throw FontException("woff table out of bounds")
            if (comp > orig) throw FontException("woff table larger compressed")
            if (orig > FontFormats.MAX_TABLE_BYTES) throw FontException("woff table too large")
            total += orig; if (total > FontFormats.MAX_SFNT_BYTES) throw FontException("woff too large")
            val data = if (comp == orig) b.copyOfRange(off.toInt(), (off + comp).toInt()) else inflate(b, off.toInt(), comp.toInt(), orig.toInt())
            tables.add(TableData(tag, data))
        }
        return SfntWriter.write(flavor, tables)
    }

    private fun inflate(b: ByteArray, off: Int, len: Int, orig: Int): ByteArray {
        val inf = Inflater()
        try {
            inf.setInput(b, off, len)
            val out = ByteArray(orig); var got = 0
            while (got < orig) {
                val n = try { inf.inflate(out, got, orig - got) } catch (e: DataFormatException) { throw FontException("woff table: bad zlib data") }
                if (n == 0) { if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break }
                got += n
            }
            if (got != orig) throw FontException("woff table: size mismatch")
            // nothing may follow the declared size
            val probe = ByteArray(1)
            try { if (!inf.finished() && inf.inflate(probe) != 0) throw FontException("woff table: more data than declared") } catch (e: DataFormatException) { throw FontException("woff table: bad zlib data") }
            return out
        } finally { inf.end() }
    }
}
