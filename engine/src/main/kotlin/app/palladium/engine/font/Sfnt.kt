package app.palladium.engine.font

/** A font file that cannot be used: malformed, truncated, over a limit or of a kind this engine does not take. */
class FontException(msg: String) : Exception(msg)

/** Bounds-checked big-endian reads over a byte range: every read past the end is a [FontException], never an index error. */
class ByteReader(val data: ByteArray, var pos: Int = 0, val end: Int = data.size) {
    init { if (pos < 0 || end > data.size || pos > end) throw FontException("bad range") }
    val remaining get() = end - pos
    fun need(n: Int) { if (n < 0 || n > end - pos) throw FontException("truncated") }
    fun u8(): Int { need(1); return data[pos++].toInt() and 0xFF }
    fun u16(): Int { need(2); val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2; return v }
    fun i16(): Int = u16().toShort().toInt()
    fun u32(): Long { need(4); val v = ((data[pos].toLong() and 0xFF) shl 24) or ((data[pos + 1].toLong() and 0xFF) shl 16) or ((data[pos + 2].toLong() and 0xFF) shl 8) or (data[pos + 3].toLong() and 0xFF); pos += 4; return v }
    fun i32(): Int = u32().toInt()
    fun skip(n: Int) { need(n); pos += n }
    fun bytes(n: Int): ByteArray { need(n); val r = data.copyOfRange(pos, pos + n); pos += n; return r }
    fun sub(n: Int): ByteReader { need(n); val r = ByteReader(data, pos, pos + n); pos += n; return r }
}

fun tagOf(s: String): Int = (s[0].code shl 24) or (s[1].code shl 16) or (s[2].code shl 8) or s[3].code
fun tagString(t: Int): String = String(charArrayOf((t ushr 24).toChar(), ((t shr 16) and 0xFF).toChar(), ((t shr 8) and 0xFF).toChar(), (t and 0xFF).toChar()))

/** Big-endian helpers on arrays. */
internal fun ByteArray.u16At(o: Int): Int = ((this[o].toInt() and 0xFF) shl 8) or (this[o + 1].toInt() and 0xFF)
internal fun ByteArray.i16At(o: Int): Int = u16At(o).toShort().toInt()
internal fun ByteArray.u32At(o: Int): Long = ((this[o].toLong() and 0xFF) shl 24) or ((this[o + 1].toLong() and 0xFF) shl 16) or ((this[o + 2].toLong() and 0xFF) shl 8) or (this[o + 3].toLong() and 0xFF)

/** What the engine needs to know about a font to match, fall back and hand it to the platform. */
class FontAxis(val tag: String, val min: Double, val default: Double, val max: Double)

/**
 * A validated TrueType/OpenType font (plain sfnt bytes). [parse] checks the table directory and the tables the platforms' font
 * loaders rely on (the checks OTS makes before Chromium uses a web font, in miniature); anything that doesn't fit is a [FontException].
 */
class Sfnt private constructor(val data: ByteArray, private val offsets: Map<Int, IntArray>) {
    val isCff get() = offsets.containsKey(CFF) || offsets.containsKey(CFF2)
    fun has(tag: Int) = offsets.containsKey(tag)
    fun tableOffset(tag: Int): Int = offsets[tag]?.get(0) ?: -1
    fun tableLength(tag: Int): Int = offsets[tag]?.get(1) ?: 0
    val tags: Set<Int> get() = offsets.keys

    val unitsPerEm: Int = data.u16At(tableOffset(HEAD) + 18)
    val numGlyphs: Int = data.u16At(tableOffset(MAXP) + 4)
    val ascent: Int get() = data.i16At(tableOffset(HHEA) + 4)
    val descent: Int get() = data.i16At(tableOffset(HHEA) + 6)
    /** OS/2 usWeightClass, or 400. */
    val weightClass: Int get() = if (has(OS2) && tableLength(OS2) >= 6) data.u16At(tableOffset(OS2) + 4) else 400
    /** Italic by OS/2 fsSelection, else head macStyle. */
    val isItalic: Boolean get() = if (has(OS2) && tableLength(OS2) >= 64) (data.u16At(tableOffset(OS2) + 62) and 1) != 0 else (data.u16At(tableOffset(HEAD) + 44) and 2) != 0

    val axes: List<FontAxis> by lazy { try { readAxes() } catch (e: Exception) { emptyList() } }
    val isVariable get() = axes.isNotEmpty()

    private fun readAxes(): List<FontAxis> {
        if (!has(FVAR)) return emptyList()
        val o = tableOffset(FVAR); val len = tableLength(FVAR)
        if (len < 16) return emptyList()
        val axesOff = data.u16At(o + 4); val count = data.u16At(o + 8); val size = data.u16At(o + 10)
        if (size < 20 || count > 64 || axesOff + count * size > len) return emptyList()
        return (0 until count).map { i ->
            val a = o + axesOff + i * size
            fun fixed(p: Int) = ((data.u32At(p).toInt()).toDouble()) / 65536.0
            FontAxis(String(data, a, 4, Charsets.ISO_8859_1), fixed(a + 4), fixed(a + 8), fixed(a + 12))
        }
    }

    /** The code points the cmap maps (pairs lo, hi, merged and sorted); empty if no usable Unicode cmap. */
    val coverage: IntArray by lazy { try { CmapReader.coverage(this) } catch (e: Exception) { IntArray(0) } }
    fun covers(cp: Int): Boolean {
        val c = coverage; var lo = 0; var hi = c.size / 2 - 1
        while (lo <= hi) { val m = (lo + hi) ushr 1; if (cp < c[m * 2]) hi = m - 1 else if (cp > c[m * 2 + 1]) lo = m + 1 else return true }
        return false
    }

    /** The advance width, in font units, of the glyph the cmap gives [cp] (0 if unmapped). For measurers that have no platform font engine (tests). */
    fun advanceUnits(cp: Int): Int {
        val g = try { CmapReader.glyph(this, cp) } catch (e: Exception) { 0 }
        if (g <= 0 || g >= numGlyphs) return 0
        val nh = data.u16At(tableOffset(HHEA) + 34)
        return data.u16At(tableOffset(HMTX) + (if (g < nh) g else nh - 1) * 4)
    }

    /** A name table string (name id), preferring Windows Unicode, then Mac Roman; null if absent. */
    fun name(id: Int): String? = try { NameReader.find(this, id) } catch (e: Exception) { null }

    companion object {
        const val MAX_TABLES = 128
        val HEAD = tagOf("head"); val HHEA = tagOf("hhea"); val MAXP = tagOf("maxp"); val HMTX = tagOf("hmtx"); val CMAP = tagOf("cmap")
        val GLYF = tagOf("glyf"); val LOCA = tagOf("loca"); val CFF = tagOf("CFF "); val CFF2 = tagOf("CFF2"); val OS2 = tagOf("OS/2"); val NAME = tagOf("name")
        val FVAR = tagOf("fvar"); val POST = tagOf("post")

        fun parse(data: ByteArray): Sfnt {
            if (data.size < 12 + 16) throw FontException("too short")
            val r = ByteReader(data)
            val version = r.u32()
            if (version != 0x00010000L && version != 0x4F54544FL && version != 0x74727565L) throw FontException("not an sfnt (version ${java.lang.Long.toHexString(version)})")
            val n = r.u16(); r.skip(6)
            if (n == 0 || n > MAX_TABLES) throw FontException("bad table count $n")
            if (data.size < 12 + n * 16) throw FontException("directory truncated")
            val map = LinkedHashMap<Int, IntArray>()
            var prevTag = Int.MIN_VALUE
            for (i in 0 until n) {
                val tag = r.i32(); r.skip(4); val off = r.u32(); val len = r.u32()
                if (off + len > data.size) throw FontException("table ${tagString(tag)} out of bounds")
                if (off < 12 + n * 16) throw FontException("table ${tagString(tag)} overlaps the directory")
                if (map.containsKey(tag)) throw FontException("duplicate table ${tagString(tag)}")
                if (i > 0 && Integer.compareUnsigned(tag, prevTag) < 0) throw FontException("directory not sorted")
                prevTag = tag
                map[tag] = intArrayOf(off.toInt(), len.toInt())
            }
            // overlapping tables: the sanitizer rejects them
            val sorted = map.entries.sortedBy { it.value[0] }
            for (i in 1 until sorted.size) { val p = sorted[i - 1].value; if (p[0].toLong() + p[1] > sorted[i].value[0]) throw FontException("tables overlap") }
            for (t in listOf(HEAD, HHEA, MAXP, HMTX, CMAP)) if (!map.containsKey(t)) throw FontException("missing ${tagString(t)} table")
            val cff = map.containsKey(CFF) || map.containsKey(CFF2)
            if (!cff && (!map.containsKey(GLYF) || !map.containsKey(LOCA))) throw FontException("no outlines (glyf/loca or CFF)")
            fun len(t: Int) = map[t]!![1]
            fun off(t: Int) = map[t]!![0]
            if (len(HEAD) < 54) throw FontException("head too short")
            if (data.u32At(off(HEAD) + 12) != 0x5F0F3CF5L) throw FontException("bad head magic")
            val upem = data.u16At(off(HEAD) + 18)
            if (upem < 16 || upem > 16384) throw FontException("bad unitsPerEm $upem")
            if (len(MAXP) < 6) throw FontException("maxp too short")
            val glyphs = data.u16At(off(MAXP) + 4)
            if (glyphs == 0) throw FontException("no glyphs")
            if (len(HHEA) < 36) throw FontException("hhea too short")
            val nh = data.u16At(off(HHEA) + 34)
            if (nh == 0 || nh > glyphs) throw FontException("bad numberOfHMetrics")
            if (len(HMTX) < nh * 4 + (glyphs - nh) * 2) throw FontException("hmtx too short")
            if (map.containsKey(LOCA) && map.containsKey(GLYF)) checkLoca(data, map, glyphs)
            if (len(CMAP) < 4) throw FontException("cmap too short")
            return Sfnt(data, map)
        }

        private fun checkLoca(data: ByteArray, map: Map<Int, IntArray>, glyphs: Int) {
            val fmt = data.i16At(map[HEAD]!![0] + 50)
            if (fmt != 0 && fmt != 1) throw FontException("bad indexToLocFormat")
            val lo = map[LOCA]!![0]; val ll = map[LOCA]!![1]; val glyfLen = (map[GLYF]?.get(1) ?: 0).toLong()
            val entry = if (fmt == 0) 2 else 4
            if (ll < (glyphs + 1) * entry) throw FontException("loca too short")
            var prev = 0L
            for (i in 0..glyphs) {
                val v = if (fmt == 0) data.u16At(lo + i * 2) * 2L else data.u32At(lo + i * 4)
                if (v < prev) throw FontException("loca not monotonic")
                if (v > glyfLen) throw FontException("loca beyond glyf")
                prev = v
            }
        }
    }
}

internal object CmapReader {
    /** The glyph id for [cp] from the best Unicode subtable (formats 4 and 12), 0 if none. */
    fun glyph(f: Sfnt, cp: Int): Int {
        val d = f.data; val o = f.tableOffset(Sfnt.CMAP); val len = f.tableLength(Sfnt.CMAP)
        val n = d.u16At(o + 2)
        if (n > 64 || 4 + n * 8 > len) return 0
        var best = -1; var bestScore = -1
        for (i in 0 until n) {
            val pid = d.u16At(o + 4 + i * 8); val eid = d.u16At(o + 6 + i * 8); val off = d.u32At(o + 8 + i * 8)
            val score = when { pid == 3 && eid == 10 -> 5; pid == 0 && (eid == 4 || eid == 6) -> 5; pid == 3 && eid == 1 -> 3; pid == 0 -> 2; else -> -1 }
            if (score > bestScore && off < len) { best = off.toInt(); bestScore = score }
        }
        if (best < 0) return 0
        val s = o + best; val avail = len - best
        when (d.u16At(s)) {
            4 -> {
                if (cp > 0xFFFF) return 0
                val segX2 = d.u16At(s + 6); val seg = segX2 / 2
                if (16 + segX2 * 4 > avail) return 0
                val endO = s + 14; val startO = endO + segX2 + 2; val deltaO = startO + segX2; val rangeO = deltaO + segX2
                for (i in 0 until seg) {
                    if (cp > d.u16At(endO + i * 2)) continue
                    val st = d.u16At(startO + i * 2)
                    if (cp < st) return 0
                    val ro = d.u16At(rangeO + i * 2); val delta = d.u16At(deltaO + i * 2)
                    if (ro == 0) return (cp + delta) and 0xFFFF
                    val p = rangeO + i * 2 + ro + (cp - st) * 2
                    if (p + 1 >= s + avail) return 0
                    val g = d.u16At(p)
                    return if (g == 0) 0 else (g + delta) and 0xFFFF
                }
            }
            12 -> {
                val groups = d.u32At(s + 12)
                if (groups > 100000 || 16 + groups * 12 > avail) return 0
                for (i in 0 until groups.toInt()) {
                    val g = s + 16 + i * 12
                    val lo = d.u32At(g); val hi = d.u32At(g + 4)
                    if (cp >= lo && cp <= hi) return (d.u32At(g + 8) + (cp - lo)).toInt()
                }
            }
        }
        return 0
    }
    /** Code point ranges covered by the best Unicode subtable (UCS-4 preferred), merged and sorted. */
    fun coverage(f: Sfnt): IntArray {
        val d = f.data; val o = f.tableOffset(Sfnt.CMAP); val len = f.tableLength(Sfnt.CMAP)
        if (len < 4) return IntArray(0)
        val n = d.u16At(o + 2)
        if (n > 64 || 4 + n * 8 > len) return IntArray(0)
        var best = -1; var bestScore = -1
        for (i in 0 until n) {
            val pid = d.u16At(o + 4 + i * 8); val eid = d.u16At(o + 6 + i * 8); val off = d.u32At(o + 8 + i * 8)
            val score = when { pid == 3 && eid == 10 -> 5; pid == 0 && (eid == 4 || eid == 6) -> 5; pid == 3 && eid == 1 -> 3; pid == 0 -> 2; else -> -1 }
            if (score > bestScore && off < len) { best = off.toInt(); bestScore = score }
        }
        if (best < 0) return IntArray(0)
        val s = o + best; val avail = len - best
        if (avail < 4) return IntArray(0)
        val ranges = ArrayList<Long>()   // lo shl 32 or hi
        fun add(lo: Int, hi: Int) { if (hi >= lo && lo >= 0) ranges.add((lo.toLong() shl 32) or hi.toLong()) }
        when (d.u16At(s)) {
            4 -> {
                if (avail < 16) return IntArray(0)
                val segX2 = d.u16At(s + 6); val seg = segX2 / 2
                if (16 + segX2 * 4 > avail) return IntArray(0)
                val endO = s + 14; val startO = endO + segX2 + 2; val deltaO = startO + segX2; val rangeO = deltaO + segX2
                for (i in 0 until seg) {
                    val e = d.u16At(endO + i * 2); val st = d.u16At(startO + i * 2)
                    if (st > e) continue
                    val ro = d.u16At(rangeO + i * 2)
                    if (ro == 0) { if (st < 0xFFFF) add(st, minOf(e, 0xFFFE)); continue }
                    // glyph ids come from the array: only code points whose glyph is not 0 are covered
                    var runStart = -1
                    for (c in st..e) {
                        if (c == 0xFFFF) break
                        val p = rangeO + i * 2 + ro + (c - st) * 2
                        val g = if (p + 1 < s + avail) d.u16At(p) else 0
                        if (g != 0) { if (runStart < 0) runStart = c } else if (runStart >= 0) { add(runStart, c - 1); runStart = -1 }
                    }
                    if (runStart >= 0) add(runStart, minOf(e, 0xFFFE))
                }
            }
            12, 13 -> {
                if (avail < 16) return IntArray(0)
                val groups = d.u32At(s + 12)
                if (groups > 100000 || 16 + groups * 12 > avail) return IntArray(0)
                for (i in 0 until groups.toInt()) {
                    val g = s + 16 + i * 12
                    val lo = d.u32At(g); val hi = d.u32At(g + 4)
                    if (lo <= 0x10FFFF && hi >= lo) add(lo.toInt(), minOf(hi, 0x10FFFFL).toInt())
                }
            }
            0 -> if (avail >= 262) { var run = -1; for (c in 0..255) { val g = d[s + 6 + c].toInt() and 0xFF; if (g != 0) { if (run < 0) run = c } else if (run >= 0) { add(run, c - 1); run = -1 } }; if (run >= 0) add(run, 255) }
            6 -> if (avail >= 10) { val first = d.u16At(s + 6); val cnt = d.u16At(s + 8); if (10 + cnt * 2 <= avail) add(first, first + cnt - 1) }
        }
        ranges.sort()
        val out = ArrayList<Int>()
        for (r in ranges) {
            val lo = (r ushr 32).toInt(); val hi = (r and 0xFFFFFFFFL).toInt()
            if (out.isNotEmpty() && lo <= out[out.size - 1] + 1) { if (hi > out[out.size - 1]) out[out.size - 1] = hi } else { out.add(lo); out.add(hi) }
        }
        return out.toIntArray()
    }
}

internal object NameReader {
    fun find(f: Sfnt, id: Int): String? {
        val d = f.data; val o = f.tableOffset(Sfnt.NAME); val len = f.tableLength(Sfnt.NAME)
        if (o < 0 || len < 6) return null
        val count = d.u16At(o + 2); val strOff = d.u16At(o + 4)
        if (6 + count * 12 > len) return null
        var best: String? = null; var bestScore = -1
        for (i in 0 until count) {
            val r = o + 6 + i * 12
            val pid = d.u16At(r); val eid = d.u16At(r + 2); val lang = d.u16At(r + 4); val nid = d.u16At(r + 6); val l = d.u16At(r + 8); val off = d.u16At(r + 10)
            if (nid != id || strOff + off + l > len) continue
            val score = when { pid == 3 && lang == 0x409 -> 4; pid == 3 -> 3; pid == 0 -> 2; pid == 1 && lang == 0 -> 1; else -> -1 }
            if (score <= bestScore) continue
            val s = o + strOff + off
            val str = if (pid == 3 || pid == 0) String(d, s, l, Charsets.UTF_16BE) else if (pid == 1) String(d, s, l, Charsets.ISO_8859_1) else continue
            best = str; bestScore = score
        }
        return best
    }
}
