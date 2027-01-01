package app.palladium.engine.net

/** Diagnostics only. Keep the names from the actual request, even if the cookie jar changes during the request. */
object NetworkTrace {
    private const val MARK = " [truncated]"
    private val cookieName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    private fun name(pair: String): String =
        pair.substringBefore('=', "").trim().takeIf(cookieName::matches) ?: "[invalid]"

    internal fun request(method: String, url: String, headers: Map<String, String>): String =
        "$method $url | " + headers.entries.joinToString(" | ") { (key, value) ->
            "$key: " + when (key.lowercase()) {
                "cookie" -> value.split(';').joinToString(", ", "[", "]", transform = ::name)
                "authorization", "proxy-authorization", "set-cookie" -> "[redacted]"
                else -> value
            }
        }

    internal fun response(status: Int, location: String?, headers: Map<String, List<String>>): String {
        val names = headers.entries.filter { it.key.equals("set-cookie", true) }
            .flatMap { it.value }.joinToString(", ") { name(it.substringBefore(';')) }
        return "  -> $status set-cookie: [$names]" + (location?.let { " Location: $it" } ?: "")
    }

    /** Reserve room for a late Cookie header when the earlier headers or URL fill the log line. */
    fun bounded(line: String, limit: Int = 3995): String {
        if (line.length <= limit) return line
        if (limit < MARK.length) return MARK.take(limit.coerceAtLeast(0))
        if (limit < 4 * MARK.length) return clip(line, limit)
        val start = line.lastIndexOf(" | Cookie: [", ignoreCase = true)
        if (start < 0 || line.startsWith("  ->")) return clip(line, limit)
        val end = line.indexOf(']', start)
        if (end < 0 || end < limit - MARK.length) return clip(line, limit)
        val names = clip(line.substring(start, end + 1), limit / 2)
        val tail = if (end == line.lastIndex || names.endsWith(MARK)) "" else MARK
        return clip(line.take(start), limit - names.length - tail.length) + names + tail
    }

    private fun clip(s: String, limit: Int) = if (s.length <= limit) s else s.take(limit - MARK.length) + MARK
}
