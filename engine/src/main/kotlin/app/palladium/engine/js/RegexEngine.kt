package app.palladium.engine.js

/**
 * ECMAScript regular expressions: parser (with the early errors of ES2025 and Annex B), compiler to a chain of matcher nodes and a
 * backtracking matcher over UTF-16 text. Replaces the translation to java.util.regex, whose semantics differ (code points instead of
 * UTF-16 units without the `u` flag, captures not reset in loops, forward references, case folding, modifiers).
 */
class RegexSyntaxError(msg: String) : Exception(msg, null, false, false)

/** A compiled pattern. [groupCount] counts capture groups (without group 0); [names] gives each group's name or null. */
class JsRegex internal constructor(val source: String, val flags: String, internal val start: RNode, val groupCount: Int, val names: List<String?>, internal val loopCount: Int, internal val ignoreCase: Boolean, internal val unicode: Boolean, val hasIndices: Boolean) {
    /** Group indexes (1-based) for each group name, in pattern order (a name may repeat in different alternatives). */
    val nameGroups: Map<String, List<Int>> by lazy { val m = LinkedHashMap<String, MutableList<Int>>(); names.forEachIndexed { i, n -> if (n != null) m.getOrPut(n) { ArrayList() }.add(i + 1) }; m }
    /** A literal first character the match must start with (no ignoreCase), -1 if unknown: lets the search skip ahead with indexOf. */
    internal var firstChar = -1
    /** The match must start at index 0 (`^` without the m flag at the start of every alternative). */
    internal var anchored = false
    /** A class every match must start with (a test on the first character), null if unknown. */
    internal var firstSet: RSet? = null

    class Match(@JvmField val caps: IntArray) {
        fun start(g: Int = 0) = caps[2 * g]
        fun end(g: Int = 0) = caps[2 * g + 1]
        fun group(s: CharSequence, g: Int = 0): String? = if (caps[2 * g] < 0 || caps[2 * g + 1] < 0) null else s.subSequence(caps[2 * g], caps[2 * g + 1]).toString()
    }

    /** Match at [from] or later (only at [from] if [sticky]); null if none. [poll] is called now and then so a runaway match can be stopped. */
    fun exec(text: CharSequence, from: Int, sticky: Boolean, poll: (() -> Unit)? = null): Match? {
        val st = RState(text, groupCount, loopCount, poll)
        var i = from
        if (unicode && i > 0 && i < text.length && Character.isLowSurrogate(text[i]) && Character.isHighSurrogate(text[i - 1])) i--
        val n = text.length
        val fc = firstChar
        if (anchored && !sticky && i > 0) return null
        val fs = firstSet
        while (i <= n) {
            if (fs != null && !sticky) {
                while (i < n) {
                    var ch = text[i].code
                    if (unicode && ch in 0xD800..0xDBFF && i + 1 < n && text[i + 1].code in 0xDC00..0xDFFF) ch = Character.toCodePoint(text[i], text[i + 1])
                    if (fs.test(ch)) break
                    i += if (ch > 0xFFFF) 2 else 1
                }
                if (i >= n) return null
            }
            if (fc >= 0 && !sticky) {
                val j = if (text is String) text.indexOf(fc.toChar(), i) else { var k = i; while (k < n && text[k].code != fc) k++; if (k < n) k else -1 }
                if (j < 0) return null
                i = j
            }
            if ((i and 0xFF) == 0 && poll != null) poll()
            if (start.m(st, i)) { st.caps[0] = i; return Match(st.caps) }
            if (sticky || anchored) return null
            i = if (unicode && i + 1 < n && Character.isHighSurrogate(text[i]) && Character.isLowSurrogate(text[i + 1])) i + 2 else i + 1
        }
        return null
    }
}

internal class RState(@JvmField val s: CharSequence, groups: Int, loops: Int, @JvmField val poll: (() -> Unit)?) {
    @JvmField val end = s.length
    @JvmField val caps = IntArray(2 * (groups + 1)) { -1 }
    @JvmField val tmp = IntArray(groups + 1)          // start of the group being matched (the end is only known at its close)
    @JvmField val cnt = IntArray(loops)
    @JvmField val lpos = IntArray(loops)
    @JvmField var steps = 0
    fun tick() { if ((++steps and 0x3FFF) == 0) poll?.invoke() }
}

internal abstract class RNode { @JvmField var next: RNode = RAccept; abstract fun m(s: RState, i: Int): Boolean }
internal object RAccept : RNode() { override fun m(s: RState, i: Int): Boolean { s.caps[1] = i; return true } }
/** End of a lookaround body: succeeds without going on (the lookaround is atomic). */
internal class RLookEnd : RNode() { override fun m(s: RState, i: Int) = true }

// ============================================================================================ character sets
internal abstract class CharSet {
    abstract fun has(c: Int): Boolean
    open val strings: List<String> get() = emptyList()
}
internal class RangeSet(private val r: IntArray) : CharSet() {   // sorted, non-overlapping [lo, hi] pairs
    override fun has(c: Int): Boolean {
        var lo = 0; var hi = r.size / 2 - 1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (c < r[2 * mid]) hi = mid - 1 else if (c > r[2 * mid + 1]) lo = mid + 1 else return true }
        return false
    }
}
internal class PredSet(val f: (Int) -> Boolean) : CharSet() { override fun has(c: Int) = f(c) }
internal class UnionSet(val parts: List<CharSet>, override val strings: List<String> = emptyList()) : CharSet() {
    override fun has(c: Int): Boolean { for (p in parts) if (p.has(c)) return true; return false }
}
internal class NotSet(val a: CharSet) : CharSet() { override fun has(c: Int) = !a.has(c) }
internal class AndSet(val a: CharSet, val b: CharSet) : CharSet() { override fun has(c: Int) = a.has(c) && b.has(c); override val strings get() = a.strings.filter { it in b.strings } }
internal class MinusSet(val a: CharSet, val b: CharSet) : CharSet() { override fun has(c: Int) = a.has(c) && !b.has(c); override val strings get() = a.strings.filter { it !in b.strings } }

internal object RegexCase {
    fun legacy(c: Int): Int {
        if (c < 128) return if (c in 97..122) c - 32 else c
        if (c in 0xD800..0xDFFF) return c
        val u = Character.toUpperCase(c)
        if (u < 128) return c
        // toUppercase must give a single code unit (not "SS" for ß and the like)
        if (c in 0x1F80..0x1FFF || c == 0xDF || c == 0x149 || c == 0x1F0 || c == 0x390 || c == 0x3B0 || c == 0x587 || (c in 0x1E96..0x1E9A) || (c in 0xFB00..0xFB17)) return if (String(Character.toChars(c)).uppercase().length != 1) c else u
        return u
    }
    fun fold(c: Int): Int {
        if (c < 128) return if (c in 65..90) c + 32 else c
        if (c == 0x130 || c == 0x131) return c
        return Character.toLowerCase(Character.toUpperCase(c))
    }
    fun canon(c: Int, unicode: Boolean) = if (unicode) fold(c) else legacy(c)
    private val unicodeEq: Map<Int, IntArray> by lazy { build(true) }
    private val legacyEq: Map<Int, IntArray> by lazy { build(false) }
    private fun build(unicode: Boolean): Map<Int, IntArray> {
        val groups = HashMap<Int, MutableList<Int>>()
        val limit = if (unicode) 0x1E950 else 0xFFFF
        for (c in 0..limit) { if (c in 0xD800..0xDFFF) continue; val k = canon(c, unicode); if (k != c || Character.toLowerCase(c) != c || Character.toUpperCase(c) != c) groups.getOrPut(k) { ArrayList(2) }.also { if (k !in it) it.add(k) }.add(c) }
        val out = HashMap<Int, IntArray>()
        for ((_, l) in groups) { val a = l.distinct().toIntArray(); if (a.size > 1) for (x in a) out[x] = a }
        return out
    }
    /** All code points with the same canonical form as [c] (including [c]). */
    fun equivalents(c: Int, unicode: Boolean): IntArray = (if (unicode) unicodeEq else legacyEq)[c] ?: intArrayOf(c)
}

// ============================================================================================ nodes
internal class RChar(val c: Int, val ic: Boolean, val u: Boolean, val back: Boolean) : RNode() {
    private val cc = if (ic) RegexCase.canon(c, u) else c
    override fun m(s: RState, i: Int): Boolean {
        if (back) {
            if (i <= 0) return false
            var ch = s.s[i - 1].code; var j = i - 1
            if (u && ch in 0xDC00..0xDFFF && j > 0 && s.s[j - 1].code in 0xD800..0xDBFF) { ch = Character.toCodePoint(s.s[j - 1], s.s[j]); j-- }
            if (!(if (ic) RegexCase.canon(ch, u) == cc else ch == c)) return false
            return next.m(s, j)
        }
        if (i >= s.end) return false
        var ch = s.s[i].code; var j = i + 1
        if (u && ch in 0xD800..0xDBFF && j < s.end && s.s[j].code in 0xDC00..0xDFFF) { ch = Character.toCodePoint(s.s[i], s.s[j]); j++ }
        if (!(if (ic) RegexCase.canon(ch, u) == cc else ch == c)) return false
        return next.m(s, j)
    }
}
/** One character (a code point in unicode mode) in [set], or any when [set] is null (dot). */
internal class RSet(val set: CharSet?, val invert: Boolean, val ic: Boolean, val u: Boolean, val back: Boolean, val dotAll: Boolean = false, val dot: Boolean = false) : RNode() {
    fun test(c: Int): Boolean {
        if (dot) return dotAll || !(c == 10 || c == 13 || c == 0x2028 || c == 0x2029)
        var r = set!!.has(c)
        if (!r && ic) { for (e in RegexCase.equivalents(c, u)) if (e != c && set.has(e)) { r = true; break } }
        return r != invert
    }
    /** Reads the character at [i] (forwards or backwards); returns its width via [w] or -1. */
    override fun m(s: RState, i: Int): Boolean {
        if (back) {
            if (i <= 0) return false
            var ch = s.s[i - 1].code; var j = i - 1
            if (u && ch in 0xDC00..0xDFFF && j > 0 && s.s[j - 1].code in 0xD800..0xDBFF) { ch = Character.toCodePoint(s.s[j - 1], s.s[j]); j-- }
            return test(ch) && next.m(s, j)
        }
        if (i >= s.end) return false
        var ch = s.s[i].code; var j = i + 1
        if (u && ch in 0xD800..0xDBFF && j < s.end && s.s[j].code in 0xDC00..0xDFFF) { ch = Character.toCodePoint(s.s[i], s.s[j]); j++ }
        return test(ch) && next.m(s, j)
    }
}
/** A class with strings (`\q{abc}`, v flag): the longest alternative that matches, then the single characters. */
internal class RStrSet(val strs: List<String>, val chars: RSet, val ic: Boolean, val u: Boolean, val back: Boolean) : RNode() {
    private val sorted = strs.sortedByDescending { it.length }
    override fun m(s: RState, i: Int): Boolean {
        for (str in sorted) {
            if (str.isEmpty()) continue
            val n = str.length
            if (back) { if (i - n >= 0 && regionEq(s.s, i - n, str, ic, u) && next.m(s, i - n)) return true }
            else if (i + n <= s.end && regionEq(s.s, i, str, ic, u) && next.m(s, i + n)) return true
        }
        chars.next = next
        if (chars.m(s, i)) return true
        return strs.any { it.isEmpty() } && next.m(s, i)
    }
}
internal fun regionEq(t: CharSequence, at: Int, str: String, ic: Boolean, u: Boolean): Boolean {
    if (!ic) { for (k in str.indices) if (t[at + k] != str[k]) return false; return true }
    var a = 0; var b = 0
    while (b < str.length) {
        if (at + a >= t.length) return false
        val c1 = Character.codePointAt(t, at + a); val c2 = Character.codePointAt(str, b)
        if (RegexCase.canon(c1, u) != RegexCase.canon(c2, u)) return false
        a += Character.charCount(c1); b += Character.charCount(c2)
    }
    return true
}

internal class RAlt(val alts: Array<RNode>) : RNode() {
    override fun m(s: RState, i: Int): Boolean { for (a in alts) { if (a.m(s, i)) return true }; return false }
}
internal class RGroupOpen(val idx: Int, val back: Boolean) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        val old = s.tmp[idx]; s.tmp[idx] = i
        if (next.m(s, i)) return true
        s.tmp[idx] = old; return false
    }
}
internal class RGroupClose(val idx: Int, val back: Boolean) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        val os = s.caps[2 * idx]; val oe = s.caps[2 * idx + 1]
        if (back) { s.caps[2 * idx] = i; s.caps[2 * idx + 1] = s.tmp[idx] } else { s.caps[2 * idx] = s.tmp[idx]; s.caps[2 * idx + 1] = i }
        if (next.m(s, i)) return true
        s.caps[2 * idx] = os; s.caps[2 * idx + 1] = oe; return false
    }
}
internal class RLook(val body: RNode, val negate: Boolean, val ncaps: Int) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        val saved = s.caps.copyOf()
        val r = body.m(s, i)
        if (negate) {
            System.arraycopy(saved, 0, s.caps, 0, saved.size)
            return !r && next.m(s, i)
        }
        if (!r) { System.arraycopy(saved, 0, s.caps, 0, saved.size); return false }
        if (next.m(s, i)) return true
        System.arraycopy(saved, 0, s.caps, 0, saved.size); return false
    }
}
internal class RAssertLine(val kind: Char, val multiline: Boolean) : RNode() {
    private fun lt(c: Char) = c == '\n' || c == '\r' || c == ' ' || c == ' '
    override fun m(s: RState, i: Int): Boolean {
        val ok = if (kind == '^') i == 0 || (multiline && lt(s.s[i - 1])) else i == s.end || (multiline && lt(s.s[i]))
        return ok && next.m(s, i)
    }
}
internal class RWordB(val negate: Boolean, val ic: Boolean, val u: Boolean) : RNode() {
    private fun w(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || (ic && u && (c == 'ſ' || c == 'K'))
    override fun m(s: RState, i: Int): Boolean {
        val a = i > 0 && w(s.s[i - 1]); val b = i < s.end && w(s.s[i])
        return ((a != b) != negate) && next.m(s, i)
    }
}
internal class RBackRef(val groups: IntArray, val ic: Boolean, val u: Boolean, val back: Boolean) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        var g = -1
        for (x in groups) if (s.caps[2 * x] >= 0 && s.caps[2 * x + 1] >= 0) { g = x; break }
        if (g < 0) return next.m(s, i)
        val a = s.caps[2 * g]; val b = s.caps[2 * g + 1]; val n = b - a
        if (back) {
            if (i - n < 0) return false
            for (k in 0 until n) { if (!eq(s.s[a + k].code, s.s[i - n + k].code)) return false }
            return next.m(s, i - n)
        }
        if (i + n > s.end) return false
        for (k in 0 until n) { if (!eq(s.s[a + k].code, s.s[i + k].code)) return false }
        return next.m(s, i + n)
    }
    private fun eq(x: Int, y: Int) = x == y || (ic && RegexCase.canon(x, u) == RegexCase.canon(y, u))
}
internal class REmptyCheck : RNode() { override fun m(s: RState, i: Int) = next.m(s, i) }

/** Greedy or lazy repetition of a one-character matcher: a tight loop instead of a recursion per character. */
internal class RStar(val one: RSet, val min: Int, val max: Int, val greedy: Boolean, val u: Boolean, val back: Boolean) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        if (back) return slow(s, i)
        if (greedy) {
            // positions after each repetition (only needed when characters are wider than one unit)
            var pos = i; var n = 0
            var wide: IntArray? = null
            while (n < max && pos < s.end) {
                var ch = s.s[pos].code; var j = pos + 1
                if (u && ch in 0xD800..0xDBFF && j < s.end && s.s[j].code in 0xDC00..0xDFFF) { ch = Character.toCodePoint(s.s[pos], s.s[j]); j++ }
                if (!one.test(ch)) break
                if (j - pos == 2 && wide == null) { wide = IntArray(maxOf(16, n * 2)); for (k in 0 until n) wide[k] = i + k + 1 }
                if (wide != null) { if (n >= wide.size) wide = wide.copyOf(wide.size * 2); wide[n] = j }
                pos = j; n++
                if ((n and 0xFFF) == 0) s.tick()
            }
            if (n < min) return false
            while (true) {
                if (next.m(s, pos)) return true
                if (n == min) return false
                n--
                pos = if (wide != null) (if (n == 0) i else wide[n - 1]) else pos - 1
                s.tick()
            }
        }
        var pos = i; var n = 0
        while (n < min) { val j = step(s, pos) ; if (j < 0) return false; pos = j; n++ }
        while (true) {
            if (next.m(s, pos)) return true
            if (n >= max) return false
            val j = step(s, pos); if (j < 0) return false
            pos = j; n++; s.tick()
        }
    }
    private fun step(s: RState, pos: Int): Int {
        if (pos >= s.end) return -1
        var ch = s.s[pos].code; var j = pos + 1
        if (u && ch in 0xD800..0xDBFF && j < s.end && s.s[j].code in 0xDC00..0xDFFF) { ch = Character.toCodePoint(s.s[pos], s.s[j]); j++ }
        return if (one.test(ch)) j else -1
    }
    private fun stepBack(s: RState, pos: Int): Int {
        if (pos <= 0) return -1
        var ch = s.s[pos - 1].code; var j = pos - 1
        if (u && ch in 0xDC00..0xDFFF && j > 0 && s.s[j - 1].code in 0xD800..0xDBFF) { ch = Character.toCodePoint(s.s[j - 1], s.s[j]); j-- }
        return if (one.test(ch)) j else -1
    }
    private fun slow(s: RState, i: Int): Boolean {
        val stack = ArrayList<Int>(); var pos = i; var n = 0
        if (greedy) {
            stack.add(pos)
            while (n < max) { val j = stepBack(s, pos); if (j < 0) break; pos = j; n++; stack.add(pos) }
            if (n < min) return false
            while (true) { if (next.m(s, pos)) return true; if (n == min) return false; n--; pos = stack[n]; s.tick() }
        }
        while (n < min) { val j = stepBack(s, pos); if (j < 0) return false; pos = j; n++ }
        while (true) { if (next.m(s, pos)) return true; if (n >= max) return false; val j = stepBack(s, pos); if (j < 0) return false; pos = j; n++; s.tick() }
    }
}

/** General repetition. The body ends in a [RLoopBack] that comes back here. */
internal class RLoop(val id: Int, val min: Int, val max: Int, val greedy: Boolean, val capLo: Int, val capHi: Int) : RNode() {
    lateinit var body: RNode
    override fun m(s: RState, i: Int): Boolean {
        val sc = s.cnt[id]; val sp = s.lpos[id]
        s.cnt[id] = 0; s.lpos[id] = -1
        if (iterate(s, i)) return true
        s.cnt[id] = sc; s.lpos[id] = sp
        return false
    }
    fun iterate(s: RState, i: Int): Boolean {
        s.tick()
        val c = s.cnt[id]
        if (c < min) return runBody(s, i)
        if (greedy) { if (c < max && runBody(s, i)) return true; return next.m(s, i) }
        if (next.m(s, i)) return true
        return c < max && runBody(s, i)
    }
    private fun runBody(s: RState, i: Int): Boolean {
        var saved: IntArray? = null
        if (capHi >= capLo) { saved = s.caps.copyOfRange(2 * capLo, 2 * capHi + 2); java.util.Arrays.fill(s.caps, 2 * capLo, 2 * capHi + 2, -1) }
        val op = s.lpos[id]
        s.lpos[id] = i; s.cnt[id]++
        if (body.m(s, i)) return true
        s.cnt[id]--; s.lpos[id] = op
        if (saved != null) System.arraycopy(saved, 0, s.caps, 2 * capLo, saved.size)
        return false
    }
}
internal class RLoopBack(val loop: RLoop) : RNode() {
    override fun m(s: RState, i: Int): Boolean {
        // an iteration that matched nothing may not repeat once the minimum is met
        if (i == s.lpos[loop.id] && s.cnt[loop.id] > loop.min) return false
        return loop.iterate(s, i)
    }
}

// ============================================================================================ AST
internal sealed class RAst
internal class AAlt(val alts: List<RAst>) : RAst()
internal class ASeq(val items: List<RAst>) : RAst()
internal class AChar(val c: Int) : RAst()
internal class ASet(val set: CharSet, val invert: Boolean, val dot: Boolean = false) : RAst()
internal class AGroup(val idx: Int, val body: RAst) : RAst()
internal class AMods(val body: RAst, val add: String, val remove: String) : RAst()
internal class ALook(val body: RAst, val ahead: Boolean, val negate: Boolean) : RAst()
internal class ABack(val groups: IntArray) : RAst()
internal class AAssert(val kind: Char) : RAst()   // ^ $ b B
internal class AQuant(val body: RAst, val min: Int, val max: Int, val greedy: Boolean, val capLo: Int, val capHi: Int) : RAst()
internal object AEmpty : RAst()

// ============================================================================================ parser
internal class RegexParser(private val src: String, flags: String) {
    private val u = 'u' in flags || 'v' in flags
    private val wordUI = u && 'i' in flags
    private val v = 'v' in flags
    private val namedMode: Boolean
    private val totalGroups: Int
    private val allNames: Set<String>
    private var pos = 0
    var groupCount = 0; private set
    val names = ArrayList<String?>()
    private val pendingNamedRefs = ArrayList<String>()
    private val maxBackref: Int get() = totalGroups

    init {
        // pre-scan: number of capture groups and whether named groups exist
        var n = 0; var i = 0; var inClass = false; var named = false
        val nm = HashSet<String>()
        while (i < src.length) {
            val c = src[i]
            if (c == '\\') { i += 2; continue }
            if (inClass) { if (c == ']') inClass = false; i++; continue }
            if (c == '[') { inClass = true; i++; continue }
            if (c == '(') {
                if (i + 1 < src.length && src[i + 1] == '?') {
                    if (i + 2 < src.length && src[i + 2] == '<' && i + 3 < src.length && src[i + 3] != '=' && src[i + 3] != '!') { n++; named = true; val e = src.indexOf('>', i); if (e > 0) nm.add(src.substring(i + 3, e)) }
                } else n++
            }
            i++
        }
        totalGroups = n; namedMode = named || u; allNames = nm
    }

    private fun err(msg: String): Nothing = throw RegexSyntaxError(msg)
    private fun more() = pos < src.length
    private fun peek(): Char = src[pos]
    private fun eat(c: Char): Boolean { if (more() && src[pos] == c) { pos++; return true }; return false }
    private fun lookingAt(s: String) = src.startsWith(s, pos)

    fun parse(): RAst {
        val r = parseDisjunction(HashSet())
        if (more()) { if (peek() == ')') err("Unmatched ')'"); err("Unexpected character") }
        // named references must exist
        for (n in pendingNamedRefs) if (n !in allNamesDeclared) err("Invalid named capture referenced")
        return r
    }
    private val allNamesDeclared = HashSet<String>()

    /** [cur]: group names declared so far on the path to here (a duplicate name is allowed only across alternatives of one disjunction). */
    private fun parseDisjunction(cur: MutableSet<String>): RAst {
        val alts = ArrayList<RAst>()
        val union = HashSet<String>()
        var mine = HashSet(cur)
        alts.add(parseAlternative(mine)); union.addAll(mine)
        while (eat('|')) { mine = HashSet(cur); alts.add(parseAlternative(mine)); union.addAll(mine) }
        cur.addAll(union)
        return if (alts.size == 1) alts[0] else AAlt(alts)
    }

    private fun parseAlternative(mine: MutableSet<String>): RAst {
        val items = ArrayList<RAst>()
        while (more() && peek() != '|' && peek() != ')') {
            val groupsBefore = groupCount
            val atom = parseTerm(mine)
            items.add(parseQuantifier(atom, groupsBefore))
        }
        return when (items.size) { 0 -> AEmpty; 1 -> items[0]; else -> ASeq(items) }
    }


    private fun parseTerm(mine: MutableSet<String>): RAst {
        val c = peek()
        when (c) {
            '^' -> { pos++; return AAssert('^') }
            '$' -> { pos++; return AAssert('$') }
            '(' -> return parseGroup(mine)
            '.' -> { pos++; return ASet(PredSet { true }, false, dot = true) }
            '[' -> return parseClass()
            '\\' -> return parseAtomEscape()
            '*', '+', '?' -> err("Nothing to repeat")
            '{' -> {
                if (u) err("Nothing to repeat")
                if (quantifierAt() != null) err("Nothing to repeat")
                pos++; return AChar('{'.code)
            }
            '}' -> { if (u) err("Lone quantifier brackets"); pos++; return AChar('}'.code) }
            ']' -> { if (u) err("Lone quantifier brackets"); pos++; return AChar(']'.code) }
            else -> return AChar(readCodePoint())
        }
    }

    private fun readCodePoint(): Int {
        val ch = src[pos]
        if (u && Character.isHighSurrogate(ch) && pos + 1 < src.length && Character.isLowSurrogate(src[pos + 1])) { val cp = Character.toCodePoint(ch, src[pos + 1]); pos += 2; return cp }
        pos++; return ch.code
    }

    private fun parseGroup(mine: MutableSet<String>): RAst {
        pos++ // (
        if (eat('?')) {
            when {
                eat(':') -> { val b = parseDisjunction(mine); closeParen(); return AMods(b, "", "") }
                eat('=') -> { val b = parseDisjunction(mine); closeParen(); return ALook(b, true, false) }
                eat('!') -> { val b = parseDisjunction(mine); closeParen(); return ALook(b, true, true) }
                lookingAt("<=") -> { pos += 2; val b = parseDisjunction(mine); closeParen(); return ALook(b, false, false) }
                lookingAt("<!") -> { pos += 2; val b = parseDisjunction(mine); closeParen(); return ALook(b, false, true) }
                eat('<') -> {
                    val name = parseGroupName()
                    if (name in mine) err("Duplicate capture group name")
                    mine.add(name)
                    val idx = ++groupCount; names.add(name); allNamesDeclared.add(name)
                    val b = parseDisjunction(mine)
                    closeParen()
                    return AGroup(idx, b)
                }
                else -> {
                    // modifiers (?ims-ims:...)
                    val save = pos
                    var add = ""; var rem = ""
                    while (more() && peek() in "ims") { add += peek(); pos++ }
                    if (eat('-')) { while (more() && peek() in "ims") { rem += peek(); pos++ } }
                    if (!eat(':') || (add.isEmpty() && rem.isEmpty() && false)) { pos = save; err("Invalid group") }
                    if (add.toSet().size != add.length || rem.toSet().size != rem.length || add.any { it in rem }) err("Repeated flag in modifiers")
                    if (add.isEmpty() && rem.isEmpty() && src[pos - 2] == '-') err("Invalid group")
                    val b = parseDisjunction(mine); closeParen()
                    return AMods(b, add, rem)
                }
            }
        }
        val idx = ++groupCount; names.add(null)
        val b = parseDisjunction(mine)
        closeParen()
        return AGroup(idx, b)
    }
    private fun closeParen() { if (!eat(')')) err("Unterminated group") }

    private fun parseGroupName(): String {
        val sb = StringBuilder()
        var first = true
        while (true) {
            if (!more()) err("Invalid capture group name")
            var cp: Int
            val ch = peek()
            if (ch == '>') { pos++; break }
            if (ch == '\\') {
                pos++
                if (!eat('u')) err("Invalid Unicode escape")
                cp = readUnicodeEscapeBody(true) ?: err("Invalid Unicode escape")
            } else {
                cp = src.codePointAt(pos); pos += Character.charCount(cp)
            }
            if (first) { if (!(Character.isUnicodeIdentifierStart(cp) || cp == '$'.code || cp == '_'.code)) err("Invalid capture group name") }
            else if (!(Character.isUnicodeIdentifierPart(cp) && !Character.isIdentifierIgnorable(cp) || cp == '$'.code || cp == 0x200C || cp == 0x200D)) err("Invalid capture group name")
            first = false
            sb.appendCodePoint(cp)
        }
        if (sb.isEmpty()) err("Invalid capture group name")
        return sb.toString()
    }

    /** After `\u`: XXXX, a surrogate pair `😀`, or {X...}; null if malformed. [forceUnicode]: braces allowed also without the u flag (group names). */
    private fun readUnicodeEscapeBody(forceUnicode: Boolean = false): Int? {
        if (more() && peek() == '{' && (u || forceUnicode)) {
            val e = src.indexOf('}', pos)
            if (e < 0) return null
            val hex = src.substring(pos + 1, e)
            if (hex.isEmpty() || !hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
            val cp = hex.toBigInteger(16)
            if (cp > java.math.BigInteger.valueOf(0x10FFFF)) return null
            pos = e + 1; return cp.toInt()
        }
        val a = hex4() ?: return null
        if ((u || forceUnicode) && a in 0xD800..0xDBFF && lookingAt("\\u")) {
            val save = pos; pos += 2
            val b = hex4()
            if (b != null && b in 0xDC00..0xDFFF) return Character.toCodePoint(a.toChar(), b.toChar())
            pos = save
        }
        return a
    }
    private fun hex4(): Int? {
        if (pos + 4 > src.length) return null
        var r = 0
        for (k in 0 until 4) { val d = Character.digit(src[pos + k], 16); if (d < 0) return null; r = r * 16 + d }
        pos += 4; return r
    }

    private fun quantifierAt(): IntArray? {
        // {n}, {n,}, {n,m}: returns [min, max] (max -1 = infinity) and does not consume
        if (!more() || peek() != '{') return null
        var i = pos + 1; val a = i
        while (i < src.length && src[i].isDigit() && src[i] in '0'..'9') i++
        if (i == a) return null
        val min = src.substring(a, i).toBigInteger()
        var max = min
        if (i < src.length && src[i] == ',') {
            i++; val b = i
            while (i < src.length && src[i] in '0'..'9') i++
            max = if (i == b) java.math.BigInteger.valueOf(-1) else src.substring(b, i).toBigInteger()
        }
        if (i >= src.length || src[i] != '}') return null
        val cap = java.math.BigInteger.valueOf(Int.MAX_VALUE.toLong())
        val mi = if (min > cap) Int.MAX_VALUE else min.toInt()
        val ma = if (max.signum() < 0) -1 else if (max > cap) Int.MAX_VALUE else max.toInt()
        if (ma != -1 && mi > ma) err("numbers out of order in {} quantifier")
        return intArrayOf(mi, ma, i + 1 - pos)
    }

    private fun parseQuantifier(atom: RAst, groupsBefore: Int): RAst {
        if (!more()) return atom
        var min: Int; var max: Int
        when (peek()) {
            '*' -> { pos++; min = 0; max = -1 }
            '+' -> { pos++; min = 1; max = -1 }
            '?' -> { pos++; min = 0; max = 1 }
            '{' -> { val q = quantifierAt() ?: run { if (u) err("Incomplete quantifier"); return atom }; pos += q[2]; min = q[0]; max = q[1] }
            else -> return atom
        }
        val greedy = !eat('?')
        if (atom is AAssert) err("Nothing to repeat")
        if (atom is ALook && (!atom.ahead || u)) err("Invalid quantifier on a lookaround")
        return AQuant(atom, min, if (max < 0) Int.MAX_VALUE else max, greedy, groupsBefore + 1, groupCount)
    }

    private fun parseAtomEscape(): RAst {
        pos++ // backslash
        if (!more()) err("\\ at end of pattern")
        val c = peek()
        when (c) {
            'b' -> { pos++; return AAssert('b') }
            'B' -> { pos++; return AAssert('B') }
            'd', 'D', 's', 'S', 'w', 'W' -> { pos++; return ASet(classEscapeSet(c), false) }
            'p', 'P' -> if (u) { pos++; val st = parsePropertyEscape(c == 'P'); return ASet(st, false) }
            'k' -> {
                if (namedMode) {
                    pos++
                    if (!eat('<')) err("Invalid named reference")
                    val name = parseGroupName()
                    pendingNamedRefs.add(name)
                    return ANamedRef(name)
                }
                pos++; return AChar('k'.code)
            }
        }
        if (c in '1'..'9') {
            val save = pos
            var n = 0
            while (more() && peek() in '0'..'9') { n = n * 10 + (peek() - '0'); pos++; if (n > 100000) break }
            if (n <= maxBackref) return ABack(intArrayOf(n))
            if (u) err("Invalid escape")
            pos = save
            if (c >= '8') { pos++; return AChar(c.code) }
            return AChar(legacyOctal())
        }
        if (c == '0') {
            pos++
            if (more() && peek() in '0'..'9') { if (u) err("Invalid decimal escape"); pos--; return AChar(legacyOctal()) }
            return AChar(0)
        }
        return AChar(characterEscape(false))
    }

    private fun legacyOctal(): Int {
        var v = 0; var n = 0
        while (more() && peek() in '0'..'7' && n < 3 && v * 8 + (peek() - '0') <= 255) { v = v * 8 + (peek() - '0'); pos++; n++ }
        return v
    }

    /** CharacterEscape (after the backslash, at the escape letter); returns the code point. [inClass]: also `\b` (backspace) and `\-`. */
    private fun characterEscape(inClass: Boolean): Int {
        val c = peek()
        when (c) {
            't' -> { pos++; return 9 }; 'n' -> { pos++; return 10 }; 'v' -> { pos++; return 11 }; 'f' -> { pos++; return 12 }; 'r' -> { pos++; return 13 }
            'c' -> {
                if (pos + 1 < src.length && (src[pos + 1] in 'a'..'z' || src[pos + 1] in 'A'..'Z')) { val r = src[pos + 1].code % 32; pos += 2; return r }
                if (u) err("Invalid unicode escape")
                if (inClass && pos + 1 < src.length && (src[pos + 1] in '0'..'9' || src[pos + 1] == '_')) { val r = src[pos + 1].code % 32; pos += 2; return r }
                return '\\'.code   // `\c` is a literal backslash, the c is read next
            }
            'x' -> {
                pos++
                if (pos + 2 <= src.length) { val a = Character.digit(src[pos], 16); val b = Character.digit(src.getOrElse(pos + 1) { 'g' }, 16); if (a >= 0 && b >= 0) { pos += 2; return a * 16 + b } }
                if (u) err("Invalid escape")
                return 'x'.code
            }
            'u' -> {
                pos++
                val save = pos
                val r = readUnicodeEscapeBody()
                if (r != null) return r
                if (u) err("Invalid Unicode escape")
                pos = save; return 'u'.code
            }
        }
        if (u) {
            if (c in "^$\\.*+?()[]{}|/") { pos++; return c.code }
            if (c == '-' && inClass) { pos++; return c.code }
            err("Invalid escape")
        }
        // Annex B identity escape (not `c` handled above; `k` when named groups exist is an error elsewhere)
        if (c == 'k' && namedMode) err("Invalid named reference")
        return readCodePoint()
    }

    // ---------------------------------------------------------------- classes
    private fun classEscapeSet(c: Char): CharSet = when (c) {
        'd' -> DIGITS
        'D' -> NotSet(DIGITS)
        's' -> SPACES
        'S' -> NotSet(SPACES)
        'w' -> wordSet(false)
        else -> NotSet(wordSet(false))
    }
    private fun wordSet(ignoreCaseUnicode: Boolean): CharSet = if (wordUI) WORD_UI else WORD
    private class Lazy(val f: () -> CharSet) : CharSet() { private val s by lazy(f); override fun has(c: Int) = s.has(c) }

    private fun parseClass(): RAst {
        pos++ // [
        val invert = eat('^')
        if (v) {
            val set = parseClassSetV()
            if (!eat(']')) err("Unterminated character class")
            if (invert && set.strings.isNotEmpty()) err("Negated character class may contain strings")
            return ASet(set, invert)
        }
        val parts = ArrayList<CharSet>(); val ranges = ArrayList<Int>()
        while (true) {
            if (!more()) err("Unterminated character class")
            if (peek() == ']') { pos++; break }
            val a = classAtom()
            if (more() && peek() == '-' && pos + 1 < src.length && src[pos + 1] != ']') {
                pos++
                val b = classAtom()
                if (a is CharSet || b is CharSet) {
                    if (u) err("Invalid character class")
                    addAtom(a, parts, ranges); ranges.add('-'.code); ranges.add('-'.code); addAtom(b, parts, ranges)
                } else {
                    val lo = a as Int; val hi = b as Int
                    if (lo > hi) err("Range out of order in character class")
                    ranges.add(lo); ranges.add(hi)
                }
            } else addAtom(a, parts, ranges)
        }
        return ASet(makeSet(parts, ranges), invert)
    }
    private fun addAtom(a: Any, parts: MutableList<CharSet>, ranges: MutableList<Int>) { if (a is CharSet) parts.add(a) else { ranges.add(a as Int); ranges.add(a) } }
    private fun makeSet(parts: List<CharSet>, ranges: List<Int>): CharSet {
        val rs = if (ranges.isEmpty()) null else RangeSet(normalize(ranges))
        return if (parts.isEmpty()) rs ?: RangeSet(IntArray(0)) else if (rs == null && parts.size == 1) parts[0] else UnionSet(if (rs != null) parts + rs else parts)
    }
    private fun normalize(r: List<Int>): IntArray {
        val pairs = (0 until r.size / 2).map { r[2 * it] to r[2 * it + 1] }.sortedBy { it.first }
        val out = ArrayList<Int>()
        for ((lo, hi) in pairs) { if (out.isNotEmpty() && lo <= out[out.size - 1] + 1) { if (hi > out[out.size - 1]) out[out.size - 1] = hi } else { out.add(lo); out.add(hi) } }
        return out.toIntArray()
    }

    /** A class atom: a code point (Int) or a CharSet (a class escape). */
    private fun classAtom(): Any {
        if (peek() == '\\') {
            pos++
            if (!more()) err("\\ at end of pattern")
            val c = peek()
            when (c) {
                'd', 'D', 's', 'S', 'w', 'W' -> { pos++; return classEscapeSet(c) }
                'p', 'P' -> if (u) { pos++; return parsePropertyEscape(c == 'P') }
                'b' -> { pos++; return 8 }
                '-' -> if (u) { pos++; return '-'.code }
                'B' -> if (u) err("Invalid escape")
                'k' -> if (!u) { pos++; return 'k'.code }
            }
            if (c in '0'..'9') {
                if (u) { if (c == '0' && !(pos + 1 < src.length && src[pos + 1] in '0'..'9')) { pos++; return 0 }; err("Invalid class escape") }
                if (c >= '8') { pos++; return c.code }
                return legacyOctal()
            }
            return characterEscape(true)
        }
        return readCodePoint()
    }

    // ---------------------------------------------------------------- v-flag class sets
    private fun parseClassSetV(): CharSet {
        val unionParts = ArrayList<CharSet>(); val unionRanges = ArrayList<Int>(); val strs = ArrayList<String>()
        var count = 0
        var firstOp: Pair<CharSet?, Int?>? = null
        var mode = ' '
        var acc: CharSet? = null
        while (more() && peek() != ']') {
            if (lookingAt("&&") || lookingAt("--")) {
                val k = peek()
                if (count == 0 || (mode != ' ' && mode != k) || (mode == ' ' && count != 1)) err("Invalid set operation in character class")
                pos += 2
                if (acc == null) acc = toSet(firstOp!!)
                mode = k
                val rhs = classSetOperand()
                acc = if (k == '&') AndSet(acc, toSet(rhs)) else MinusSet(acc, toSet(rhs))
                continue
            }
            if (mode != ' ') err("Invalid set operation in character class")
            val operand = classSetOperand()
            count++
            if (count == 1) firstOp = operand
            if (operand.second != null && operand.first == null && more() && peek() == '-' && !lookingAt("--")) {
                pos++
                val hi = classSetOperand()
                val lo = operand.second!!; val h = hi.second ?: err("Invalid character class")
                if (hi.first != null) err("Invalid character class")
                if (lo > h) err("Range out of order in character class")
                unionRanges.add(lo); unionRanges.add(h); count++
            } else {
                val cs = operand.first
                if (cs != null) { unionParts.add(cs); strs.addAll(cs.strings) }
                else { val c = operand.second!!; unionRanges.add(c); unionRanges.add(c) }
            }
        }
        if (acc != null) return acc
        return UnionSet(unionParts + (if (unionRanges.isEmpty()) emptyList() else listOf<CharSet>(RangeSet(normalize(unionRanges)))), strs.toList())
    }
    private fun toSet(p: Pair<CharSet?, Int?>): CharSet = p.first ?: RangeSet(intArrayOf(p.second!!, p.second!!))

    /** One operand: (set, null) for a nested class / escape / string alternatives, (null, cp) for a single character. */
    private fun classSetOperand(): Pair<CharSet?, Int?> {
        if (!more()) err("Unterminated character class")
        val c = peek()
        if (c == '[') {
            pos++
            val inv = eat('^')
            val inner = parseClassSetV()
            if (!eat(']')) err("Unterminated character class")
            if (inv) { if (inner.strings.isNotEmpty()) err("Negated character class may contain strings"); return NotSet(inner) to null }
            return inner to null
        }
        if (c == '\\') {
            pos++
            if (!more()) err("\\ at end of pattern")
            val e = peek()
            when (e) {
                'd', 'D', 's', 'S', 'w', 'W' -> { pos++; return classEscapeSet(e) to null }
                'p', 'P' -> { pos++; return parsePropertyEscape(e == 'P') to null }
                'q' -> {
                    pos++; if (!eat('{')) err("Invalid escape")
                    val alts = ArrayList<String>(); val sb = StringBuilder()
                    while (true) {
                        if (!more()) err("Invalid escape")
                        val ch = peek()
                        if (ch == '}') { pos++; alts.add(sb.toString()); break }
                        if (ch == '|') { pos++; alts.add(sb.toString()); sb.setLength(0); continue }
                        if (ch == '\\') { pos++; if (!more()) err("Invalid escape"); if (peek() == 'b') { pos++; sb.appendCodePoint(8) } else sb.appendCodePoint(characterEscapeV()) } else sb.appendCodePoint(readCodePoint())
                    }
                    val singles = alts.filter { it.codePointCount(0, it.length) == 1 }.map { it.codePointAt(0) }
                    val multi = alts.filter { it.codePointCount(0, it.length) != 1 }
                    val rs = RangeSet(normalize(singles.flatMap { listOf(it, it) }))
                    return UnionSet(listOf(rs), multi) to null
                }
                'b' -> { pos++; return null to 8 }
            }
            return null to characterEscapeV()
        }
        if (c in "()[]{}/-|") err("Invalid character in character class")
        if (pos + 1 < src.length && src[pos + 1] == c && c in "&!#$%*+,.:;<=>?@^`~") err("Invalid set operation in character class")
        return null to readCodePoint()
    }
    private fun characterEscapeV(): Int {
        val c = peek()
        if (c in "&-!#%,:;<=>@`~") { pos++; return c.code }
        if (c == '0' && !(pos + 1 < src.length && src[pos + 1] in '0'..'9')) { pos++; return 0 }
        return characterEscape(true)
    }

    // ---------------------------------------------------------------- property escapes
    private fun parsePropertyEscape(negate: Boolean): CharSet {
        if (!eat('{')) err("Invalid property name")
        val e = src.indexOf('}', pos); if (e < 0) err("Invalid property name")
        val body = src.substring(pos, e); pos = e + 1
        val eq = body.indexOf('=')
        val set: CharSet = if (eq >= 0) UnicodeProps.withValue(body.substring(0, eq), body.substring(eq + 1)) ?: err("Invalid property name")
        else UnicodeProps.lone(body, v) ?: err("Invalid property name")
        if (negate && set.strings.isNotEmpty()) err("Invalid property name")
        return if (negate) NotSet(set) else set
    }

    companion object {
        val DIGITS: CharSet = RangeSet(intArrayOf('0'.code, '9'.code))
        val WORD_UI: CharSet = UnionSet(listOf(RangeSet(intArrayOf('0'.code, '9'.code, 'A'.code, 'Z'.code, '_'.code, '_'.code, 'a'.code, 'z'.code, 0x17F, 0x17F, 0x212A, 0x212A))))
        val WORD: CharSet = RangeSet(intArrayOf('0'.code, '9'.code, 'A'.code, 'Z'.code, '_'.code, '_'.code, 'a'.code, 'z'.code))
        val SPACES: CharSet = RangeSet(intArrayOf(9, 13, 32, 32, 0xA0, 0xA0, 0x1680, 0x1680, 0x2000, 0x200A, 0x2028, 0x2029, 0x202F, 0x202F, 0x205F, 0x205F, 0x3000, 0x3000, 0xFEFF, 0xFEFF))
    }
}
internal class ANamedRef(val name: String) : RAst()

// ============================================================================================ Unicode properties
internal object UnicodeProps {
    private val gcMap: Map<String, IntArray> by lazy {
        val m = HashMap<String, IntArray>()
        fun put(names: List<String>, vararg types: Int) { for (n in names) m[n] = types }
        put(listOf("Lu", "Uppercase_Letter"), Character.UPPERCASE_LETTER.toInt()); put(listOf("Ll", "Lowercase_Letter"), Character.LOWERCASE_LETTER.toInt())
        put(listOf("Lt", "Titlecase_Letter"), Character.TITLECASE_LETTER.toInt()); put(listOf("Lm", "Modifier_Letter"), Character.MODIFIER_LETTER.toInt()); put(listOf("Lo", "Other_Letter"), Character.OTHER_LETTER.toInt())
        put(listOf("LC", "Cased_Letter"), Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt())
        put(listOf("L", "Letter"), Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt(), Character.MODIFIER_LETTER.toInt(), Character.OTHER_LETTER.toInt())
        put(listOf("Mn", "Nonspacing_Mark"), Character.NON_SPACING_MARK.toInt()); put(listOf("Mc", "Spacing_Mark"), Character.COMBINING_SPACING_MARK.toInt()); put(listOf("Me", "Enclosing_Mark"), Character.ENCLOSING_MARK.toInt())
        put(listOf("M", "Mark", "Combining_Mark"), Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())
        put(listOf("Nd", "Decimal_Number", "digit"), Character.DECIMAL_DIGIT_NUMBER.toInt()); put(listOf("Nl", "Letter_Number"), Character.LETTER_NUMBER.toInt()); put(listOf("No", "Other_Number"), Character.OTHER_NUMBER.toInt())
        put(listOf("N", "Number"), Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt())
        put(listOf("Pc", "Connector_Punctuation"), Character.CONNECTOR_PUNCTUATION.toInt()); put(listOf("Pd", "Dash_Punctuation"), Character.DASH_PUNCTUATION.toInt()); put(listOf("Ps", "Open_Punctuation"), Character.START_PUNCTUATION.toInt())
        put(listOf("Pe", "Close_Punctuation"), Character.END_PUNCTUATION.toInt()); put(listOf("Pi", "Initial_Punctuation"), Character.INITIAL_QUOTE_PUNCTUATION.toInt()); put(listOf("Pf", "Final_Punctuation"), Character.FINAL_QUOTE_PUNCTUATION.toInt()); put(listOf("Po", "Other_Punctuation"), Character.OTHER_PUNCTUATION.toInt())
        put(listOf("P", "Punctuation", "punct"), Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(), Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(), Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(), Character.OTHER_PUNCTUATION.toInt())
        put(listOf("Sm", "Math_Symbol"), Character.MATH_SYMBOL.toInt()); put(listOf("Sc", "Currency_Symbol"), Character.CURRENCY_SYMBOL.toInt()); put(listOf("Sk", "Modifier_Symbol"), Character.MODIFIER_SYMBOL.toInt()); put(listOf("So", "Other_Symbol"), Character.OTHER_SYMBOL.toInt())
        put(listOf("S", "Symbol"), Character.MATH_SYMBOL.toInt(), Character.CURRENCY_SYMBOL.toInt(), Character.MODIFIER_SYMBOL.toInt(), Character.OTHER_SYMBOL.toInt())
        put(listOf("Zs", "Space_Separator"), Character.SPACE_SEPARATOR.toInt()); put(listOf("Zl", "Line_Separator"), Character.LINE_SEPARATOR.toInt()); put(listOf("Zp", "Paragraph_Separator"), Character.PARAGRAPH_SEPARATOR.toInt())
        put(listOf("Z", "Separator"), Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt())
        put(listOf("Cc", "Control", "cntrl"), Character.CONTROL.toInt()); put(listOf("Cf", "Format"), Character.FORMAT.toInt()); put(listOf("Cs", "Surrogate"), Character.SURROGATE.toInt()); put(listOf("Co", "Private_Use"), Character.PRIVATE_USE.toInt()); put(listOf("Cn", "Unassigned"), Character.UNASSIGNED.toInt())
        put(listOf("C", "Other"), Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt())
        m
    }
    private fun gc(types: IntArray): CharSet = PredSet { c -> types.contains(Character.getType(c)) }

    private fun scriptOf(v: String): Character.UnicodeScript? {
        if (v.isEmpty() || !v[0].isUpperCase()) return null
        if (v == "SignWriting") return Character.UnicodeScript.SIGNWRITING
        val sc = try { Character.UnicodeScript.forName(v) } catch (e: IllegalArgumentException) { return null }
        // only the canonical long name (Latin, Old_Italic) or the four-letter code (Latn) with their exact case
        val canonical = sc.name.split('_').joinToString("_") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }
        if (v == canonical) return sc
        if (v.length == 4 && v[0].isUpperCase() && v.substring(1) == v.substring(1).lowercase()) return sc
        return null
    }

    fun withValue(name: String, value: String): CharSet? = when (name) {
        "General_Category", "gc" -> gcMap[value]?.let { gc(it) }
        "Script", "sc" -> scriptOf(value)?.let { s -> PredSet { c -> try { Character.UnicodeScript.of(c) == s } catch (e: IllegalArgumentException) { false } } }
        "Script_Extensions", "scx" -> scriptOf(value)?.let { s -> PredSet { c -> try { Character.UnicodeScript.of(c) == s } catch (e: IllegalArgumentException) { false } } }
        else -> null
    }

    fun lone(name: String, vFlag: Boolean): CharSet? {
        gcMap[name]?.let { return gc(it) }
        return when (name) {
            "Any" -> PredSet { true }
            "ASCII" -> PredSet { it < 128 }
            "Assigned" -> PredSet { Character.getType(it) != Character.UNASSIGNED.toInt() }
            "ASCII_Hex_Digit", "AHex" -> PredSet { it < 128 && Character.digit(it, 16) >= 0 }
            "Hex_Digit", "Hex" -> PredSet { Character.digit(it, 16) >= 0 && (it < 128 || it in 0xFF10..0xFF19 || it in 0xFF21..0xFF26 || it in 0xFF41..0xFF46) }
            "Alphabetic", "Alpha" -> PredSet { Character.isAlphabetic(it) }
            "Lowercase", "Lower" -> PredSet { Character.isLowerCase(it) }
            "Uppercase", "Upper" -> PredSet { Character.isUpperCase(it) }
            "White_Space", "space" -> PredSet { Character.isWhitespace(it) && it != 0x1C && it != 0x1D && it != 0x1E && it != 0x1F || it == 0x85 || it == 0xA0 || it == 0x2007 || it == 0x202F }
            "ID_Start", "IDS" -> PredSet { Character.isUnicodeIdentifierStart(it) }
            "ID_Continue", "IDC" -> PredSet { Character.isUnicodeIdentifierPart(it) && !Character.isIdentifierIgnorable(it) }
            "Ideographic", "Ideo" -> PredSet { Character.isIdeographic(it) }
            "Emoji" -> PredSet { Character.isEmoji(it) }
            "Emoji_Presentation", "EPres" -> PredSet { Character.isEmojiPresentation(it) }
            "Emoji_Modifier", "EMod" -> PredSet { Character.isEmojiModifier(it) }
            "Emoji_Modifier_Base", "EBase" -> PredSet { Character.isEmojiModifierBase(it) }
            "Emoji_Component", "EComp" -> PredSet { Character.isEmojiComponent(it) }
            "Extended_Pictographic", "ExtPict" -> PredSet { Character.isExtendedPictographic(it) }
            else -> null
        }
    }
}

// ============================================================================================ compiler
internal class RegexCompiler(private val flags: String, private val nameGroups: Map<String, List<Int>>, private val groupCount: Int) {
    private var loops = 0
    val loopCount get() = loops
    private val u = 'u' in flags || 'v' in flags
    private class Fl(val i: Boolean, val m: Boolean, val s: Boolean)

    fun compile(ast: RAst, back: Boolean = false): RNode {
        val fl = Fl('i' in flags, 'm' in flags, 's' in flags)
        return c(ast, RAccept, fl, back)
    }

    private fun single(a: RAst, fl: Fl, back: Boolean): RSet? = when (a) {
        is ASet -> if (a.dot) RSet(null, false, fl.i, u, back, dotAll = fl.s, dot = true) else if (a.set.strings.isEmpty()) RSet(a.set, a.invert, fl.i, u, back) else null
        is AChar -> if (!fl.i && !(u && a.c > 0xFFFF)) RSet(PredSet { it == a.c }, false, false, u, back) else null
        else -> null
    }

    private fun c(a: RAst, next: RNode, fl: Fl, back: Boolean): RNode = when (a) {
        is AEmpty -> next
        is AChar -> RChar(a.c, fl.i, u, back).also { it.next = next }
        is ASet -> {
            if (a.set.strings.isNotEmpty()) RStrSet(a.set.strings, RSet(a.set, a.invert, fl.i, u, back), fl.i, u, back).also { it.next = next }
            else if (a.dot) RSet(null, false, fl.i, u, back, dotAll = fl.s, dot = true).also { it.next = next }
            else RSet(a.set, a.invert, fl.i, u, back).also { it.next = next }
        }
        is ASeq -> { var n = next; val items = if (back) a.items else a.items.asReversed(); for (x in items) n = c(x, n, fl, back); n }
        is AAlt -> RAlt(Array(a.alts.size) { c(a.alts[it], next, fl, back) })
        is AGroup -> {
            val open = RGroupOpen(a.idx, back); val close = RGroupClose(a.idx, back)
            close.next = next
            val body = c(a.body, close, fl, back)
            open.next = body; open
        }
        is AMods -> {
            val nf = Fl(if ('i' in a.add) true else if ('i' in a.remove) false else fl.i, if ('m' in a.add) true else if ('m' in a.remove) false else fl.m, if ('s' in a.add) true else if ('s' in a.remove) false else fl.s)
            c(a.body, next, nf, back)
        }
        is ALook -> {
            val body = c(a.body, RLookEnd(), fl, !a.ahead)
            RLook(body, a.negate, groupCount).also { it.next = next }
        }
        is ABack -> RBackRef(a.groups, fl.i, u, back).also { it.next = next }
        is ANamedRef -> RBackRef((nameGroups[a.name] ?: emptyList()).toIntArray(), fl.i, u, back).also { it.next = next }
        is AAssert -> when (a.kind) {
            '^', '$' -> RAssertLine(a.kind, fl.m).also { it.next = next }
            'b' -> RWordB(false, fl.i, u).also { it.next = next }
            else -> RWordB(true, fl.i, u).also { it.next = next }
        }
        is AQuant -> {
            if (a.max == 0) next
            else {
                val one = single(a.body, fl, back)
                if (one != null && a.capHi < a.capLo) RStar(one, a.min, a.max, a.greedy, u, back).also { it.next = next }
                else {
                    val id = loops++
                    val loop = RLoop(id, a.min, a.max, a.greedy, a.capLo, a.capHi)
                    loop.next = next
                    loop.body = c(a.body, RLoopBack(loop), fl, back)
                    loop
                }
            }
        }
    }
}

object RegexEngine {
    /** Early error check of a regular expression literal (parse only); throws [RegexSyntaxError]. */
    fun validate(source: String, flags: String) {
        for (f in flags) if (f !in "dgimsuyv" || flags.count { it == f } > 1) throw RegexSyntaxError("Invalid regular expression flags")
        if ('u' in flags && 'v' in flags) throw RegexSyntaxError("Invalid regular expression flags")
        RegexParser(source, flags).parse()
    }

    /** Compiles [source] with [flags]; throws [RegexSyntaxError] (message as V8 words it, without the "Invalid regular expression" prefix). */
    fun compile(source: String, flags: String): JsRegex {
        val p = RegexParser(source, flags)
        val ast = p.parse()
        val groupNames = p.names
        val ng = LinkedHashMap<String, MutableList<Int>>()
        groupNames.forEachIndexed { i, n -> if (n != null) ng.getOrPut(n) { ArrayList() }.add(i + 1) }
        val comp = RegexCompiler(flags, ng, p.groupCount)
        val start = comp.compile(ast)
        val re = JsRegex(source, flags, start, p.groupCount, groupNames, comp.loopCount, 'i' in flags, 'u' in flags || 'v' in flags, 'd' in flags)
        re.firstChar = literalFirst(ast, 'i' in flags)
        re.anchored = 'm' !in flags && startsAnchored(ast)
        re.firstSet = firstClass(ast, 'i' in flags, 'u' in flags || 'v' in flags)
        return re
    }
    private fun startsAnchored(a: RAst): Boolean = when (a) {
        is AAssert -> a.kind == '^'
        is ASeq -> a.items.isNotEmpty() && startsAnchored(a.items[0])
        is AGroup -> startsAnchored(a.body)
        is AAlt -> a.alts.all { startsAnchored(it) }
        else -> false
    }
    private fun firstClass(a: RAst, ic: Boolean, u: Boolean): RSet? = when {
        a is ASet && !a.dot && a.set.strings.isEmpty() -> RSet(a.set, a.invert, ic, u, false)
        a is ASeq -> if (a.items.isEmpty()) null else firstClass(a.items[0], ic, u)
        a is AGroup -> firstClass(a.body, ic, u)
        a is AQuant && a.min >= 1 -> firstClass(a.body, ic, u)
        else -> null
    }
    private fun literalFirst(a: RAst, ic: Boolean): Int = when {
        ic -> -1
        a is AChar -> if (a.c < 0xD800) a.c else -1
        a is ASeq -> if (a.items.isEmpty()) -1 else literalFirst(a.items[0], ic)
        a is AGroup -> literalFirst(a.body, ic)
        else -> -1
    }
}
