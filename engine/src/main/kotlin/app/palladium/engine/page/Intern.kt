package app.palladium.engine.page

/**
 * One copy of the short strings that parsers produce over and over: JS identifier names and short string literals, CSS property names and
 * short values. A loaded NYT page held a million Strings, 110 thousand of them distinct (each with its own byte array: about 40 bytes
 * of headers apiece); the same names in every function's constants and every rule's declarations were separate copies.
 * Bounded (a page that makes up endless distinct names fills it once, then strings pass through unchanged); [clear]ed with the other shared caches.
 */
object Intern {
    private const val MAX_LEN = 32
    private const val MAX_ENTRIES = 30_000
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>(4096)

    @JvmStatic fun of(s: String): String {
        if (s.length > MAX_LEN) return s
        map[s]?.let { return it }
        if (map.size >= MAX_ENTRIES) return s
        return map.putIfAbsent(s, s) ?: s
    }
    fun clear() = map.clear()
    val size get() = map.size
}
