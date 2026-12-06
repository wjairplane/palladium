package app.palladium.engine.font

/**
 * WOFF 2.0 (W3C Recommendation): a table directory, then every table in one Brotli stream; glyf/loca and hmtx may be stored
 * transformed (glyph outlines as separate streams, flags and coordinates packed as "triplets", metrics without the side bearings
 * that equal the glyph's xMin). [decode] rebuilds the plain sfnt, as the reference decoder does (glyphs are written normalized,
 * padded to 4 bytes). Font collections are not supported. Every length is checked; the output is capped.
 */
object Woff2 {
    private val KNOWN = ("cmap head hhea hmtx maxp name OS/2 post cvt  fpgm glyf loca prep CFF  VORG EBDT EBLC gasp hdmx kern LTSH PCLT VDMX vhea vmtx BASE GDEF GPOS GSUB EBSC JSTF MATH CBDT CBLC COLR CPAL SVG  sbix acnt avar bdat bloc bsln cvar fdsc feat fmtx fvar gvar hsty just lcar mort morx opbd prop trak Zapf Silf Glat Gloc Feat Sill")
        .let { s -> IntArray(63) { tagOf(s.substring(it * 5, it * 5 + 4)) } }
    private val GLYF = Sfnt.GLYF; private val LOCA = Sfnt.LOCA; private val HMTX = Sfnt.HMTX

    private class Entry(val tag: Int, val flags: Int, val origLength: Int, val transformLength: Int, val transformed: Boolean) { var offset = 0 }

    private fun base128(r: ByteReader): Long {
        var acc = 0L
        for (i in 0 until 5) {
            val b = r.u8()
            if (i == 0 && b == 0x80) throw FontException("woff2: leading zero in UIntBase128")
            if (acc and 0xFE000000L != 0L) throw FontException("woff2: UIntBase128 overflow")
            acc = (acc shl 7) or (b and 0x7F).toLong()
            if (b and 0x80 == 0) return acc
        }
        throw FontException("woff2: UIntBase128 too long")
    }
    private fun read255(r: ByteReader): Int {
        val c = r.u8()
        return when (c) { 253 -> r.u16(); 255 -> r.u8() + 253; 254 -> r.u8() + 506; else -> c }
    }

    fun decode(b: ByteArray): ByteArray {
        val r = ByteReader(b)
        r.skip(4); val flavor = r.i32(); val length = r.u32(); val n = r.u16(); r.skip(2); val totalSfnt = r.u32(); val compSize = r.u32()
        if (length > b.size) throw FontException("woff2: length beyond the data")
        if (n == 0 || n > Sfnt.MAX_TABLES) throw FontException("woff2: bad table count")
        if (flavor == 0x74746366) throw FontException("font collections are not supported")
        r.pos = 48
        val entries = ArrayList<Entry>(n); var streamLen = 0L; val seen = HashSet<Int>()
        for (i in 0 until n) {
            val flags = r.u8()
            val idx = flags and 0x3F
            val tag = if (idx == 63) r.i32() else KNOWN[idx]
            if (!seen.add(tag)) throw FontException("woff2: duplicate table")
            val version = flags shr 6
            val orig = base128(r)
            val transformed = if (tag == GLYF || tag == LOCA) version == 0 else version != 0
            val tlen = if (transformed) base128(r) else orig
            if (orig > FontFormats.MAX_TABLE_BYTES || tlen > FontFormats.MAX_TABLE_BYTES) throw FontException("woff2: table too large")
            if (tag == LOCA && transformed && tlen != 0L) throw FontException("woff2: transformed loca must be empty")
            if (tag == HMTX && version > 1 || tag != GLYF && tag != LOCA && tag != HMTX && version != 0) throw FontException("woff2: unknown transform")
            streamLen += tlen
            if (streamLen > FontFormats.MAX_SFNT_BYTES) throw FontException("woff2: too large")
            entries.add(Entry(tag, flags, orig.toInt(), tlen.toInt(), transformed))
        }
        if (seen.contains(GLYF) != seen.contains(LOCA) || entries.firstOrNull { it.tag == GLYF }?.transformed != entries.firstOrNull { it.tag == LOCA }?.transformed) throw FontException("woff2: glyf and loca must come together")
        if (compSize <= 0 || r.pos + compSize > b.size) throw FontException("woff2: compressed data out of bounds")
        val raw = Brotli.decode(b, r.pos, compSize.toInt(), maxOutput = streamLen.toInt(), sizeHint = streamLen.toInt())
        if (raw.size.toLong() != streamLen) throw FontException("woff2: decompressed size mismatch")
        var o = 0
        for (e in entries) { e.offset = o; o += e.transformLength }

        val out = ArrayList<TableData>(n)
        var glyf: Reconstructed? = null
        val byTag = entries.associateBy { it.tag }
        val gEntry = byTag[GLYF]
        val head = byTag[Sfnt.HEAD]
        if (gEntry != null && gEntry.transformed) glyf = reconstructGlyf(raw, gEntry)
        for (e in entries) {
            when {
                e.tag == GLYF && e.transformed -> out.add(TableData(GLYF, glyf!!.glyf))
                e.tag == LOCA && e.transformed -> out.add(TableData(LOCA, glyf!!.loca))
                e.tag == HMTX && e.transformed -> {
                    val hhea = byTag[Sfnt.HHEA] ?: throw FontException("woff2: hmtx without hhea")
                    val maxp = byTag[Sfnt.MAXP] ?: throw FontException("woff2: hmtx without maxp")
                    if (hhea.transformed || maxp.transformed || hhea.origLength < 36 || maxp.origLength < 6) throw FontException("woff2: bad hhea/maxp")
                    val numHM = raw.u16At(hhea.offset + 34); val numGlyphs = raw.u16At(maxp.offset + 4)
                    if (glyf == null || glyf.xMin.size != numGlyphs) throw FontException("woff2: hmtx needs the glyf transform")
                    out.add(TableData(HMTX, reconstructHmtx(raw, e, numHM, numGlyphs, glyf.xMin)))
                }
                e.tag == Sfnt.HEAD && glyf != null -> {
                    if (e.origLength < 54) throw FontException("woff2: head too short")
                    val h = raw.copyOfRange(e.offset, e.offset + e.origLength)
                    h[50] = (glyf.indexFormat shr 8).toByte(); h[51] = glyf.indexFormat.toByte()   // indexToLocFormat follows the rebuilt loca
                    out.add(TableData(Sfnt.HEAD, h))
                }
                else -> { if (e.transformed) throw FontException("woff2: unsupported transform"); out.add(TableData(e.tag, raw, e.offset, e.origLength)) }
            }
        }
        if (head == null && gEntry != null) throw FontException("woff2: no head table")
        return SfntWriter.write(flavor, out, layoutAsGiven = true)
    }

    private class Reconstructed(val glyf: ByteArray, val loca: ByteArray, val xMin: IntArray, val indexFormat: Int)

    private fun withSign(flag: Int, v: Int) = if (flag and 1 != 0) v else -v

    private fun reconstructGlyf(raw: ByteArray, e: Entry): Reconstructed {
        val r = ByteReader(raw, e.offset, e.offset + e.transformLength)
        val version = r.u16(); val optionFlags = r.u16()
        if (version != 0) throw FontException("woff2: unknown glyf transform version")
        val numGlyphs = r.u16(); val indexFormat = r.u16()
        if (indexFormat > 1) throw FontException("woff2: bad index format")
        val sizes = LongArray(7) { r.u32() }
        var total = 0L; for (s in sizes) total += s
        if (total > r.remaining) throw FontException("woff2: glyf streams exceed the table")
        fun next(n: Long): ByteReader = r.sub(n.toInt())
        val nContours = next(sizes[0]); val nPoints = next(sizes[1]); val flagS = next(sizes[2]); val glyphS = next(sizes[3])
        val compS = next(sizes[4]); val bboxS = next(sizes[5]); val instrS = next(sizes[6])
        val overlap = if (optionFlags and 1 != 0) { val n = (numGlyphs + 7) shr 3; r.need(n); r.sub(n) } else null
        val bboxBitmapLen = ((numGlyphs + 31) shr 5) shl 2
        val bitmap = bboxS.sub(bboxBitmapLen)

        val out = java.io.ByteArrayOutputStream(maxOf(1024, e.origLength))
        val loca = IntArray(numGlyphs + 1); val xMins = IntArray(numGlyphs)
        fun w16(v: Int) { out.write(v shr 8); out.write(v) }
        for (g in 0 until numGlyphs) {
            loca[g] = out.size()
            val nc = nContours.i16()
            val hasBbox = bitmap.data[bitmap.pos + (g shr 3)].toInt() and (0x80 shr (g and 7)) != 0
            if (nc == 0) { if (hasBbox) throw FontException("woff2: empty glyph with a bbox"); continue }
            val start = out.size()
            if (nc > 0) {
                val endPts = IntArray(nc); var pts = 0
                for (c in 0 until nc) { pts += read255(nPoints); if (pts > 0xFFFF) throw FontException("woff2: too many points"); endPts[c] = pts - 1 }
                val flags = IntArray(pts); val xs = IntArray(pts); val ys = IntArray(pts)
                flagS.need(pts)
                var x = 0; var y = 0
                for (p in 0 until pts) {
                    val f = flagS.u8()
                    val fl = f and 0x7F
                    val nb = if (fl < 84) 1 else if (fl < 120) 2 else if (fl < 124) 3 else 4
                    glyphS.need(nb)
                    val d = glyphS.data; val q = glyphS.pos
                    val dx: Int; val dy: Int
                    when {
                        fl < 10 -> { dx = 0; dy = withSign(fl, ((fl and 14) shl 7) + (d[q].toInt() and 0xFF)) }
                        fl < 20 -> { dx = withSign(fl, (((fl - 10) and 14) shl 7) + (d[q].toInt() and 0xFF)); dy = 0 }
                        fl < 84 -> { val b0 = fl - 20; val b1 = d[q].toInt() and 0xFF
                            dx = withSign(fl, 1 + (b0 and 0x30) + (b1 shr 4)); dy = withSign(fl shr 1, 1 + ((b0 and 0x0C) shl 2) + (b1 and 0x0F)) }
                        fl < 120 -> { val b0 = fl - 84
                            dx = withSign(fl, 1 + ((b0 / 12) shl 8) + (d[q].toInt() and 0xFF)); dy = withSign(fl shr 1, 1 + (((b0 % 12) shr 2) shl 8) + (d[q + 1].toInt() and 0xFF)) }
                        fl < 124 -> { val b2 = d[q + 1].toInt() and 0xFF
                            dx = withSign(fl, ((d[q].toInt() and 0xFF) shl 4) + (b2 shr 4)); dy = withSign(fl shr 1, ((b2 and 0x0F) shl 8) + (d[q + 2].toInt() and 0xFF)) }
                        else -> { dx = withSign(fl, ((d[q].toInt() and 0xFF) shl 8) + (d[q + 1].toInt() and 0xFF)); dy = withSign(fl shr 1, ((d[q + 2].toInt() and 0xFF) shl 8) + (d[q + 3].toInt() and 0xFF)) }
                    }
                    glyphS.pos += nb
                    x += dx; y += dy
                    if (x < -32768 || x > 32767 || y < -32768 || y > 32767) throw FontException("woff2: coordinate out of range")
                    xs[p] = x; ys[p] = y; flags[p] = if (f and 0x80 == 0) 1 else 0
                }
                val instrLen = read255(glyphS)
                instrS.need(instrLen)
                var xMin = 0; var yMin = 0; var xMax = 0; var yMax = 0
                if (hasBbox) { xMin = bboxS.i16(); yMin = bboxS.i16(); xMax = bboxS.i16(); yMax = bboxS.i16() }
                else if (pts > 0) { xMin = xs.min(); xMax = xs.max(); yMin = ys.min(); yMax = ys.max() }
                w16(nc); w16(xMin); w16(yMin); w16(xMax); w16(yMax)
                for (c in 0 until nc) w16(endPts[c])
                w16(instrLen); out.write(instrS.data, instrS.pos, instrLen); instrS.pos += instrLen
                // flags with repeats, then x, then y (the reference decoder's normalized form)
                val fbuf = ByteArray(pts * 2 + 2); var fn = 0; var lastIdx = 0
                val xb = java.io.ByteArrayOutputStream(pts * 2); val yb = java.io.ByteArrayOutputStream(pts * 2)
                var lastFlag = -1; var repeat = 0; var px = 0; var py = 0
                for (p in 0 until pts) {
                    var f = flags[p]
                    val ddx = xs[p] - px; val ddy = ys[p] - py; px = xs[p]; py = ys[p]
                    if (ddx == 0) f = f or 16 else if (ddx > -256 && ddx < 256) { f = f or 2 or (if (ddx > 0) 16 else 0); xb.write(Math.abs(ddx)) } else { xb.write(ddx shr 8); xb.write(ddx) }
                    if (ddy == 0) f = f or 32 else if (ddy > -256 && ddy < 256) { f = f or 4 or (if (ddy > 0) 32 else 0); yb.write(Math.abs(ddy)) } else { yb.write(ddy shr 8); yb.write(ddy) }
                    if (p == 0 && overlap != null && overlap.data[overlap.pos + (g shr 3)].toInt() and (0x80 shr (g and 7)) != 0) f = f or 0x40
                    if (p > 0 && f == lastFlag && repeat != 255) { if (repeat == 0) fbuf[lastIdx] = (fbuf[lastIdx].toInt() or 8).toByte(); repeat++ }
                    else { if (repeat != 0) { fbuf[fn++] = repeat.toByte(); repeat = 0 }; lastIdx = fn; fbuf[fn++] = f.toByte() }
                    lastFlag = f
                }
                if (repeat != 0) fbuf[fn++] = repeat.toByte()
                out.write(fbuf, 0, fn)
                xb.writeTo(out); yb.writeTo(out)
                xMins[g] = xMin
            } else {
                // composite glyph: copy the component records, find out whether instructions follow
                val startPos = compS.pos
                var haveInstr = false
                while (true) {
                    val flags = compS.u16(); compS.skip(2)
                    compS.skip(if (flags and 1 != 0) 4 else 2)
                    if (flags and 8 != 0) compS.skip(2) else if (flags and 0x40 != 0) compS.skip(4) else if (flags and 0x80 != 0) compS.skip(8)
                    if (flags and 0x100 != 0) haveInstr = true
                    if (flags and 0x20 == 0) break
                }
                if (!hasBbox) throw FontException("woff2: composite glyph without bbox")
                val xMin = bboxS.i16(); val yMin = bboxS.i16(); val xMax = bboxS.i16(); val yMax = bboxS.i16()
                w16(-1); w16(xMin); w16(yMin); w16(xMax); w16(yMax)
                out.write(compS.data, startPos, compS.pos - startPos)
                if (haveInstr) { val il = read255(glyphS); instrS.need(il); w16(il); out.write(instrS.data, instrS.pos, il); instrS.pos += il }
                xMins[g] = xMin
            }
            while ((out.size() - 0) and 3 != 0) out.write(0)
            if (out.size() > FontFormats.MAX_TABLE_BYTES) throw FontException("woff2: glyf too large")
            if (start == out.size()) throw FontException("woff2: empty glyph record")
        }
        loca[numGlyphs] = out.size()
        val glyf = out.toByteArray()
        val l = if (indexFormat == 0) {
            if (glyf.size > 0x1FFFE) throw FontException("woff2: glyf too large for short loca")
            ByteArray((numGlyphs + 1) * 2).also { for (i in 0..numGlyphs) { val v = loca[i] shr 1; it[i * 2] = (v shr 8).toByte(); it[i * 2 + 1] = v.toByte() } }
        } else ByteArray((numGlyphs + 1) * 4).also { for (i in 0..numGlyphs) { val v = loca[i]; it[i * 4] = (v ushr 24).toByte(); it[i * 4 + 1] = (v shr 16).toByte(); it[i * 4 + 2] = (v shr 8).toByte(); it[i * 4 + 3] = v.toByte() } }
        return Reconstructed(glyf, l, xMins, indexFormat)
    }

    private fun reconstructHmtx(raw: ByteArray, e: Entry, numHM: Int, numGlyphs: Int, xMin: IntArray): ByteArray {
        val r = ByteReader(raw, e.offset, e.offset + e.transformLength)
        val flags = r.u8()
        if (flags and 0xFC != 0) throw FontException("woff2: reserved hmtx flags")
        val proportional = flags and 1 != 0; val mono = flags and 2 != 0
        if (numHM == 0 || numHM > numGlyphs) throw FontException("woff2: bad numberOfHMetrics")
        val adv = IntArray(numHM) { r.u16() }
        val lsb = IntArray(numGlyphs)
        for (i in 0 until numHM) lsb[i] = if (proportional) xMin[i] else r.i16()
        for (i in numHM until numGlyphs) lsb[i] = if (mono) xMin[i] else r.i16()
        val out = ByteArray(numHM * 4 + (numGlyphs - numHM) * 2)
        var p = 0
        for (i in 0 until numGlyphs) {
            if (i < numHM) { out[p++] = (adv[i] shr 8).toByte(); out[p++] = adv[i].toByte() }
            out[p++] = (lsb[i] shr 8).toByte(); out[p++] = lsb[i].toByte()
        }
        return out
    }
}
