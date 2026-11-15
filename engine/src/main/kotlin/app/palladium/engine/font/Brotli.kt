package app.palladium.engine.font

/** The input is not a valid Brotli stream, or decodes to more than the allowed size. */
class BrotliException(msg: String) : Exception(msg)

/**
 * A Brotli (RFC 7932) decoder in plain Kotlin, for WOFF2 fonts: Android has no public Brotli decoder and the engine takes no
 * libraries. The whole stream is decoded to memory (a font is small); [maxOutput] bounds what a hostile stream may expand to.
 * The structure follows the RFC and google/brotli's `decode.c` (MIT license); the static dictionary (a resource, 122,784 bytes)
 * and the transform tables ([BrotliTables]) are generated from those sources. Not supported: the large-window extension.
 */
object Brotli {
    private const val NUM_TRANSFORMS = 121
    private val SIZE_BITS = intArrayOf(0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5)
    private val OFFSETS = intArrayOf(0, 0, 0, 0, 0, 4096, 9216, 21504, 35840, 44032, 53248, 63488, 74752, 87040, 93696, 100864, 104704, 106752, 108928, 113536, 115968, 118528, 119872, 121280, 122016, 122784)
    private val INS_BASE = intArrayOf(0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594)
    private val INS_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24)
    private val COPY_BASE = intArrayOf(2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118)
    private val COPY_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24)
    private val BLOCK_BASE = intArrayOf(1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497, 753, 1265, 2289, 4337, 8433, 16625)
    private val BLOCK_EXTRA = intArrayOf(2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24)
    private val CELL_INS = intArrayOf(0, 0, 0, 0, 8, 8, 0, 16, 8, 16, 16)
    private val CELL_COPY = intArrayOf(0, 8, 0, 8, 0, 8, 16, 0, 16, 8, 16)
    private val DELTA = intArrayOf(-1, 1, -2, 2, -3, 3)
    private val CL_ORDER = intArrayOf(1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15)
    private val CL_LEN = intArrayOf(2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4)
    private val CL_VAL = intArrayOf(0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5)

    private val dictionary: ByteArray by lazy {
        val s = Brotli::class.java.getResourceAsStream("/app/palladium/engine/font/brotli-dictionary.bin") ?: throw BrotliException("dictionary resource missing")
        s.use { it.readBytes() }.also { if (it.size != 122784) throw BrotliException("dictionary resource has the wrong size") }
    }

    /** Decodes [src] (from [off], [len] bytes). */
    fun decode(src: ByteArray, off: Int = 0, len: Int = src.size - off, maxOutput: Int = 64 shl 20, sizeHint: Int = 0): ByteArray {
        if (off < 0 || len < 0 || off + len > src.size) throw BrotliException("bad range")
        return Decoder(src, off, off + len, maxOutput, sizeHint).run()
    }

    /** A canonical prefix code; the first bit read is the code's most significant bit. */
    private class Huff(lengths: IntArray, n: Int) {
        val count = IntArray(16); val sorted: IntArray; var single = -1
        init {
            var nonzero = 0; var last = 0
            for (i in 0 until n) { val l = lengths[i]; if (l > 0) { count[l]++; nonzero++; last = i } }
            if (nonzero == 1) single = last
            val offs = IntArray(17); for (l in 1..15) offs[l + 1] = offs[l] + count[l]
            sorted = IntArray(nonzero)
            for (i in 0 until n) { val l = lengths[i]; if (l > 0) sorted[offs[l]++] = i }
        }
    }

    private class Decoder(val src: ByteArray, var pos: Int, val end: Int, val maxOut: Int, hint: Int) {
        var buf = 0L; var nbits = 0
        var out = ByteArray(if (hint in 1..maxOut) hint else minOf(maxOf(1024, (end - pos) * 4), maxOut)); var outLen = 0
        var windowSize = 0
        var d0 = 4; var d1 = 11; var d2 = 15; var d3 = 16   // the last distances persist across meta-blocks

        fun fill() { while (nbits <= 48 && pos < end) { buf = buf or ((src[pos++].toLong() and 0xFF) shl nbits); nbits += 8 } }
        fun bits(n: Int): Int {
            if (n == 0) return 0
            if (nbits < n) { fill(); if (nbits < n) throw BrotliException("unexpected end of input") }
            val v = (buf and ((1L shl n) - 1)).toInt(); buf = buf ushr n; nbits -= n; return v
        }
        fun bit(): Int = bits(1)
        fun alignToByte() { val r = nbits and 7; if (r != 0) { if (bits(r) != 0) throw BrotliException("nonzero padding") } }

        fun symbol(h: Huff): Int {
            if (h.single >= 0) return h.single
            var code = 0; var first = 0; var index = 0
            for (l in 1..15) {
                code = code or bit()
                val c = h.count[l]
                if (code - first < c) return h.sorted[index + code - first]
                index += c; first = (first + c) shl 1; code = code shl 1
            }
            throw BrotliException("bad prefix code")
        }

        fun ensure(extra: Int) {
            val need = outLen.toLong() + extra
            if (need > maxOut) throw BrotliException("output exceeds limit")
            if (need > out.size) out = out.copyOf(minOf(maxOf(need, out.size * 2L), maxOut.toLong()).toInt())
        }

        /** Room for a transform's pieces: the limit is checked on what is really written (the output is only a little over it at most). */
        fun ensureSoft(extra: Int) {
            val need = outLen.toLong() + extra
            if (need > out.size) out = out.copyOf(minOf(maxOf(need, out.size * 2L), maxOut + 64L).toInt())
        }

        fun varLen(): Int { // 1..256
            if (bit() == 0) return 1
            val n = bits(3)
            return if (n == 0) 2 else 1 + (1 shl n) + bits(n)
        }

        fun readPrefixCode(alphabet: Int): Huff {
            val lengths = IntArray(alphabet)
            val hskip = bits(2)
            if (hskip == 1) {
                val nsym = bits(2) + 1
                var maxBits = 0; while ((1 shl maxBits) < alphabet) maxBits++
                val syms = IntArray(nsym)
                for (i in 0 until nsym) { syms[i] = bits(maxBits); if (syms[i] >= alphabet) throw BrotliException("symbol out of range") }
                for (i in 0 until nsym) for (j in i + 1 until nsym) if (syms[i] == syms[j]) throw BrotliException("duplicate symbol")
                when (nsym) {
                    1 -> lengths[syms[0]] = 1
                    2 -> { syms.sort(); lengths[syms[0]] = 1; lengths[syms[1]] = 1 }
                    3 -> { if (syms[1] > syms[2]) { val t = syms[1]; syms[1] = syms[2]; syms[2] = t }; lengths[syms[0]] = 1; lengths[syms[1]] = 2; lengths[syms[2]] = 2 }
                    else -> if (bit() == 0) { syms.sort(); for (s in syms) lengths[s] = 2 }
                        else { if (syms[2] > syms[3]) { val t = syms[2]; syms[2] = syms[3]; syms[3] = t }; lengths[syms[0]] = 1; lengths[syms[1]] = 2; lengths[syms[2]] = 3; lengths[syms[3]] = 3 }
                }
                val h = Huff(lengths, alphabet)
                if (nsym == 1) h.single = syms[0]
                return h
            }
            val cl = IntArray(18); var space = 32; var num = 0
            for (i in hskip until 18) {
                fill()
                val v = (buf and 15).toInt()
                if (nbits < CL_LEN[v]) throw BrotliException("unexpected end of input")
                buf = buf ushr CL_LEN[v]; nbits -= CL_LEN[v]
                val l = CL_VAL[v]
                cl[CL_ORDER[i]] = l
                if (l != 0) { space -= 32 shr l; num++; if (space <= 0) break }
            }
            if (num != 1 && space != 0) throw BrotliException("bad code length code")
            val clh = Huff(cl, 18)
            var sym = 0; var prevLen = 8; var repeat = 0; var repeatLen = 0; var sp = 32768
            while (sym < alphabet && sp > 0) {
                val c = symbol(clh)
                if (c < 16) {
                    repeat = 0
                    lengths[sym++] = c
                    if (c != 0) { prevLen = c; sp -= 32768 shr c }
                } else {
                    val extraBits = if (c == 16) 2 else 3
                    val newLen = if (c == 16) prevLen else 0
                    if (repeatLen != newLen) { repeat = 0; repeatLen = newLen }
                    val old = repeat
                    if (repeat > 0) { repeat -= 2; repeat = repeat shl extraBits }
                    repeat += bits(extraBits) + 3
                    val delta = repeat - old
                    if (sym + delta > alphabet) throw BrotliException("code length repeat overflows")
                    if (repeatLen != 0) { for (k in 0 until delta) lengths[sym++] = repeatLen; sp -= delta shl (15 - repeatLen) } else sym += delta
                }
            }
            if (sp != 0) throw BrotliException("incomplete or oversubscribed prefix code")
            return Huff(lengths, alphabet)
        }

        fun readContextMap(size: Int, ntrees: Int): IntArray {
            val map = IntArray(size)
            if (ntrees < 2) return map
            val rleMax = if (bit() == 1) bits(4) + 1 else 0
            val h = readPrefixCode(ntrees + rleMax)
            var i = 0
            while (i < size) {
                val s = symbol(h)
                if (s == 0) map[i++] = 0
                else if (s <= rleMax) { val run = (1 shl s) + bits(s); if (i + run > size) throw BrotliException("context map run too long"); i += run }
                else map[i++] = s - rleMax
            }
            if (bit() == 1) { // inverse move to front
                val mtf = IntArray(256) { it }
                for (k in 0 until size) { val idx = map[k]; val v = mtf[idx]; map[k] = v; System.arraycopy(mtf, 0, mtf, 1, idx); mtf[0] = v }
            }
            return map
        }

        fun run(): ByteArray {
            // stream header
            windowSize = if (bit() == 0) 16 else { val n = bits(3); if (n != 0) 17 + n else { val m = bits(3); if (m == 0) 17 else if (m == 1) throw BrotliException("large window not supported") else 8 + m } }
            windowSize = (1 shl windowSize) - 16
            while (true) {
                val last = bit() == 1
                if (last && bit() == 1) break
                val nib = bits(2)
                if (nib == 3) { // metadata
                    if (bit() != 0) throw BrotliException("reserved bit")
                    val sb = bits(2); var skip = 0
                    for (i in 0 until sb) { val b = bits(8); if (i == sb - 1 && sb > 1 && b == 0) throw BrotliException("bad metadata length"); skip = skip or (b shl (8 * i)) }
                    if (sb > 0) skip += 1
                    alignToByte()
                    for (i in 0 until skip) bits(8)
                    if (last) break
                    continue
                }
                val mlenM1 = bits((nib + 4) * 4)
                if (nib > 0 && (mlenM1 ushr ((nib + 3) * 4)) == 0) throw BrotliException("bad meta-block length")
                val mlen = mlenM1 + 1
                if (!last && bit() == 1) { // uncompressed
                    alignToByte(); ensure(mlen)
                    for (i in 0 until mlen) out[outLen++] = bits(8).toByte()
                    continue
                }
                metaBlock(mlen)
                if (last) break
            }
            if (outLen > maxOut) throw BrotliException("output exceeds limit")
            return if (outLen == out.size) out else out.copyOf(outLen)
        }

        fun metaBlock(mlen: Int) {
            val nbt = IntArray(3); val typeCode = arrayOfNulls<Huff>(3); val countCode = arrayOfNulls<Huff>(3)
            val bType = IntArray(3); val prev = intArrayOf(1, 1, 1); val last = IntArray(3); val remain = IntArray(3)
            for (k in 0 until 3) {
                nbt[k] = varLen(); remain[k] = 1 shl 24
                if (nbt[k] >= 2) { typeCode[k] = readPrefixCode(nbt[k] + 2); countCode[k] = readPrefixCode(26); remain[k] = readCount(countCode[k]!!) }
            }
            // bType[k] current, prev[k] second last, last[k] last
            for (k in 0 until 3) { bType[k] = 0; last[k] = 0; prev[k] = 1 }
            val npostfix = bits(2); val ndirect = bits(4) shl npostfix
            val modes = IntArray(nbt[0]) { bits(2) }
            val ntreesL = varLen(); val ctxL = readContextMap(64 * nbt[0], ntreesL)
            val ntreesD = varLen(); val ctxD = readContextMap(4 * nbt[2], ntreesD)
            val treesL = Array(ntreesL) { readPrefixCode(256) }
            val treesI = Array(nbt[1]) { readPrefixCode(704) }
            val distAlphabet = 16 + ndirect + (48 shl npostfix)
            val treesD = Array(ntreesD) { readPrefixCode(distAlphabet) }

            fun switchBlock(k: Int) {
                val s = symbol(typeCode[k]!!)
                var t = when (s) { 0 -> prev[k]; 1 -> last[k] + 1; else -> s - 2 }
                if (t >= nbt[k]) t -= nbt[k]
                if (t < 0 || t >= nbt[k]) throw BrotliException("bad block type")
                prev[k] = last[k]; last[k] = t; bType[k] = t
                remain[k] = readCount(countCode[k]!!)
            }

            val start = outLen; val limit = start.toLong() + mlen
            // the four last distances: d0 last, d1 second last, ...
            val lut = BrotliTables.CONTEXT_LUT
            while (outLen < limit) {
                if (remain[1] == 0) switchBlock(1)
                remain[1]--
                val cmd = symbol(treesI[bType[1]])
                val cell = cmd shr 6
                val insCode = CELL_INS[cell] + ((cmd shr 3) and 7); val copyCode = CELL_COPY[cell] + (cmd and 7)
                val insLen = INS_BASE[insCode] + bits(INS_EXTRA[insCode])
                val copyLen = COPY_BASE[copyCode] + bits(COPY_EXTRA[copyCode])
                if (insLen.toLong() + outLen > limit) throw BrotliException("insert past the end of the meta-block")
                ensure(insLen)
                for (i in 0 until insLen) {
                    if (remain[0] == 0) switchBlock(0)
                    remain[0]--
                    val p1 = if (outLen > 0) out[outLen - 1].toInt() and 0xFF else 0
                    val p2 = if (outLen > 1) out[outLen - 2].toInt() and 0xFF else 0
                    val m = modes[bType[0]] shl 9
                    val ctx = (lut[m + p1].toInt() and 0xFF) or (lut[m + 256 + p2].toInt() and 0xFF)
                    out[outLen++] = symbol(treesL[ctxL[bType[0] * 64 + ctx]]).toByte()
                }
                if (outLen >= limit) break
                var dcode: Int
                if (cell < 2) dcode = 0
                else {
                    if (remain[2] == 0) switchBlock(2)
                    remain[2]--
                    val c = if (copyLen > 4) 3 else copyLen - 2
                    dcode = symbol(treesD[ctxD[bType[2] * 4 + c]])
                }
                var distance: Int
                if (dcode < 16) {
                    distance = when {
                        dcode < 4 -> when (dcode) { 0 -> d0; 1 -> d1; 2 -> d2; else -> d3 }
                        dcode < 10 -> d0 + DELTA[dcode - 4]
                        else -> d1 + DELTA[dcode - 10]
                    }
                    if (distance <= 0) throw BrotliException("bad distance")
                } else if (dcode < 16 + ndirect) distance = dcode - 15
                else {
                    val dist = dcode - ndirect - 16
                    val lcode = dist and ((1 shl npostfix) - 1)
                    val hcode = dist shr npostfix
                    val nb = 1 + (hcode shr 1)
                    val offset = ((2 + (hcode and 1)) shl nb) - 4
                    distance = ((offset + bits(nb)) shl npostfix) + lcode + ndirect + 1
                    if (distance <= 0) throw BrotliException("distance overflow")
                }
                val maxDist = minOf(outLen, windowSize)
                if (distance <= maxDist) {
                    if (outLen + copyLen.toLong() > limit) throw BrotliException("copy past the end of the meta-block")
                    ensure(copyLen)
                    var s = outLen - distance
                    for (i in 0 until copyLen) out[outLen++] = out[s++]
                    if (dcode != 0) { d3 = d2; d2 = d1; d1 = d0; d0 = distance }
                } else {
                    if (copyLen < 4 || copyLen > 24) throw BrotliException("bad dictionary reference length")
                    val wordId = distance - maxDist - 1
                    val nb = SIZE_BITS[copyLen]
                    val idx = wordId and ((1 shl nb) - 1); val tr = wordId ushr nb
                    if (tr >= NUM_TRANSFORMS) throw BrotliException("bad transform")
                    val n = transform(dictionary, OFFSETS[copyLen] + idx * copyLen, copyLen, tr, limit)
                    if (outLen > limit || outLen > maxOut) throw BrotliException("dictionary word past the end of the meta-block")
                    if (n < 0) throw BrotliException("bad transform")
                }
            }
            if (outLen.toLong() != limit) throw BrotliException("meta-block length mismatch")
        }

        fun readCount(h: Huff): Int { val s = symbol(h); return BLOCK_BASE[s] + bits(BLOCK_EXTRA[s]) }

        /** Appends transform [t] of the dictionary word to the output; returns its length. */
        fun transform(dict: ByteArray, wo: Int, wl: Int, t: Int, limit: Long): Int {
            val ps = BrotliTables.PREFIX_SUFFIX; val map = BrotliTables.PREFIX_SUFFIX_MAP; val tt = BrotliTables.TRANSFORMS
            val pre = tt[t * 3]; val type = tt[t * 3 + 1]; val suf = tt[t * 3 + 2]
            val before = outLen
            ensureSoft(wl + 40)
            var p = map[pre]; val pl = ps[p++].toInt()
            for (i in 0 until pl) out[outLen++] = ps[p++]
            var ws = wo; var len = wl
            if (type in 1..9) len -= type else if (type in 12..20) { val skip = type - 11; ws += skip; len -= skip }
            if (len < 0) len = 0
            val wstart = outLen
            for (i in 0 until len) out[outLen++] = dict[ws + i]
            if (type == 10) upper(wstart, len) else if (type == 11) { var i = 0; var rem = len; while (rem > 0) { val s = upper(wstart + i, rem); i += s; rem -= s } }
            p = map[suf]; val sl = ps[p++].toInt()
            for (i in 0 until sl) out[outLen++] = ps[p++]
            return outLen - before
        }

        /** Upper-cases the UTF-8 character at [at] (RFC 7932 section 8); returns its length. */
        fun upper(at: Int, remaining: Int): Int {
            val c = out[at].toInt() and 0xFF
            if (c < 0xC0) { if (c in 'a'.code..'z'.code) out[at] = (c xor 32).toByte(); return 1 }
            if (c < 0xE0) { if (remaining >= 2) out[at + 1] = ((out[at + 1].toInt() and 0xFF) xor 32).toByte(); return 2 }
            if (remaining >= 3) out[at + 2] = ((out[at + 2].toInt() and 0xFF) xor 5).toByte()
            return 3
        }
    }
}
