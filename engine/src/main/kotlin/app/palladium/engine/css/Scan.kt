package app.palladium.engine.css

/**
 * Hand-written scanners for what regexes did on hot paths (each regex use is a native call on Android, and compiling one costs
 * far more than scanning a short string). Same results as the regexes they replaced.
 */
object Scan {
    /** What the regex class `\s` matches. */
    fun isWs(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' || c == '\u000b'

    /** `s.split(Regex("\\s+"))`: runs of white space separate; a leading or trailing run leaves an empty first or last string, as split does. */
    fun splitWs(s: String): List<String> = splitBy(s) { isWs(it) }
    /** `s.split(Regex("[\\s,]+"))`. */
    fun splitWsComma(s: String): List<String> = splitBy(s) { it == ',' || isWs(it) }
    private inline fun splitBy(s: String, sep: (Char) -> Boolean): List<String> {
        val out = ArrayList<String>(4)
        var start = 0; var i = 0; val n = s.length
        while (i < n) {
            if (sep(s[i])) {
                out.add(s.substring(start, i))
                while (i < n && sep(s[i])) i++
                start = i
            } else i++
        }
        out.add(s.substring(start))
        return out
    }
    /** `s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }`. */
    fun words(s: String): List<String> {
        val out = ArrayList<String>(4); var i = 0; val n = s.length
        while (i < n) {
            while (i < n && isWs(s[i])) i++
            val a = i
            while (i < n && !isWs(s[i])) i++
            if (i > a) out.add(s.substring(a, i))
        }
        return out
    }
    /** `s.replace(Regex("\\s+"), " ")`. */
    fun collapseWs(s: String): String {
        var i = 0; val n = s.length
        // nothing to do: no white space other than single spaces
        while (i < n) { val c = s[i]; if (c != ' ' && isWs(c) || c == ' ' && i + 1 < n && isWs(s[i + 1])) break; i++ }
        if (i == n) return s
        val sb = StringBuilder(n); sb.append(s, 0, i)
        while (i < n) { if (isWs(s[i])) { sb.append(' '); while (i < n && isWs(s[i])) i++ } else sb.append(s[i++]) }
        return sb.toString()
    }
    /** `Regex("^[0-9.]+").find(s)?.value`: the digits and dots the string starts with, or null. */
    fun leadingNumber(s: String): String? { var i = 0; while (i < s.length && (s[i] in '0'..'9' || s[i] == '.')) i++; return if (i == 0) null else s.substring(0, i) }
    /** Whether [s] ends with `!important` (white space allowed after the `!` and at the end, any case): the index of the `!`, else -1. */
    fun importantAt(s: String): Int {
        var e = s.length; while (e > 0 && isWs(s[e - 1])) e--
        if (e < 9 || !s.regionMatches(e - 9, "important", 0, 9, ignoreCase = true)) return -1
        var b = e - 9; while (b > 0 && isWs(s[b - 1])) b--
        return if (b > 0 && s[b - 1] == '!') b - 1 else -1
    }
    /** `Regex("^-?[0-9.]+(deg|grad|rad|turn)$").matches(s)`. */
    fun isAngle(s: String): Boolean {
        var i = 0; if (i < s.length && s[i] == '-') i++
        val a = i; while (i < s.length && (s[i] in '0'..'9' || s[i] == '.')) i++
        if (i == a) return false
        val u = s.substring(i); return u == "deg" || u == "grad" || u == "rad" || u == "turn"
    }
    /** `Regex("^-?\\d+$").matches(s)`. */
    fun isInt(s: String): Boolean { var i = 0; if (i < s.length && s[i] == '-') i++; if (i == s.length) return false; while (i < s.length) { if (s[i] !in '0'..'9') return false; i++ }; return true }
    /** `k.replace(Regex("[A-Z]")) { "-" + it.value.lowercase() }`: camelCase to kebab-case. */
    fun kebab(k: String): String {
        var any = false; for (c in k) if (c in 'A'..'Z') { any = true; break }
        if (!any) return k
        val sb = StringBuilder(k.length + 4); for (c in k) if (c in 'A'..'Z') sb.append('-').append(c + 32) else sb.append(c)
        return sb.toString()
    }
}

/** One `name(args)` of [Scan.calls]. */
class Call(val name: String, val args: String)

/**
 * The function calls in [v], in order, as `Regex("([a-zA-Z0-9]+)\\(([^)]*(?:\\([^)]*\\)[^)]*)*)\\)")` found them (with [dash], names may
 * hold `-` and are lower case letters: the filter list's `([a-z-]+)\\(([^)]*)\\)`), but with any depth of parentheses in the arguments.
 */
fun Scan.calls(v: String, dash: Boolean = false): List<Call> {
    val out = ArrayList<Call>(4); var i = 0; val n = v.length
    fun id(c: Char) = if (dash) c in 'a'..'z' || c == '-' else c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
    while (i < n) {
        if (!id(v[i])) { i++; continue }
        val a = i; while (i < n && id(v[i])) i++
        if (i >= n || v[i] != '(') continue
        var depth = 0; var j = i
        while (j < n) { val c = v[j]; if (c == '(') depth++ else if (c == ')') { depth--; if (depth == 0) break }; j++ }
        if (j >= n) break
        out.add(Call(v.substring(a, i), v.substring(i + 1, j)))
        i = j + 1
    }
    return out
}
