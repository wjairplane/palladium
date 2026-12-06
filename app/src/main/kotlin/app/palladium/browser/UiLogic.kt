package app.palladium.browser

/** Pure helpers of the browser chrome (no Android classes, so they have plain unit tests). */

/** How the address bar shows a URL: [host] in full ink, [rest] (path, query, fragment) muted. */
class UrlParts(val secure: Boolean, val host: String, val rest: String) {
    val text get() = host + rest
}

object UrlDisplay {
    /** Splits [url] for display: the scheme is dropped (the lock icon says https), the host is everything up to the first `/`, `?` or `#`. */
    fun split(url: String): UrlParts {
        val u = url.trim()
        val secure = u.startsWith("https://", ignoreCase = true)
        val noScheme = when {
            secure -> u.substring(8)
            u.startsWith("http://", ignoreCase = true) -> u.substring(7)
            else -> u
        }
        // `data:` and other opaque URLs have no host: all of it is the host part (cut so a huge data URL stays cheap to draw)
        if (!secure && !u.startsWith("http://", ignoreCase = true) && u.contains(':') && !u.contains("://")) return UrlParts(false, noScheme.take(80), "")
        var end = noScheme.length
        for (c in "/?#") { val i = noScheme.indexOf(c); if (i in 0 until end) end = i }
        var host = noScheme.substring(0, end)
        var rest = noScheme.substring(end)
        if (rest == "/") rest = ""   // a bare "example.com/" reads better as "example.com"
        if (host.isEmpty()) { host = noScheme; rest = "" }
        return UrlParts(secure, host, rest)
    }

    /** The host for a title when a page has none ("https://www.example.com/a" -> "example.com"). */
    fun shortHost(url: String): String = split(url).host.removePrefix("www.").substringBefore(':').ifEmpty { url }
}

object RelativeTime {
    /** "Just now", "2 min ago", "1 h ago", "3 d ago"; older than 30 days: "Over a month ago". [now] and [then] are epoch milliseconds. */
    fun format(now: Long, then: Long): String {
        val s = (now - then) / 1000
        return when {
            s < 60 -> "Just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            s < 30 * 86400L -> "${s / 86400} d ago"
            else -> "Over a month ago"
        }
    }
}

/** The new tab page's round tiles: the first letter of the title and a pastel colour that rotates with the tile's position. */
object Tiles {
    /** (background, letter) colours of the light tiles from the design; [dark] are their night versions. */
    val light = listOf(0xFFE8EEF7.toInt() to 0xFF0B57D0.toInt(), 0xFFFCEBDD.toInt() to 0xFF9A4A00.toInt(), 0xFFE3F1E7.toInt() to 0xFF1E6B35.toInt(), 0xFFF3E6F6.toInt() to 0xFF7A2E8C.toInt())
    val dark = listOf(0xFF27324A.toInt() to 0xFFA8C7FA.toInt(), 0xFF45331F.toInt() to 0xFFF2B079.toInt(), 0xFF223A2A.toInt() to 0xFF9AD7A8.toInt(), 0xFF40264A.toInt() to 0xFFE0B3EC.toInt())

    fun colors(index: Int, night: Boolean): Pair<Int, Int> = (if (night) dark else light)[Math.floorMod(index, 4)]

    /** The tile's letter: the first letter or digit of the title (else of the host), upper-cased; "•" if there is none. */
    fun letter(title: String, url: String): String {
        for (s in listOf(title, UrlDisplay.shortHost(url))) {
            val c = s.firstOrNull { it.isLetterOrDigit() } ?: continue
            return c.uppercaseChar().toString()
        }
        return "•"
    }

    /** The tile's label: the title, else the host. */
    fun label(title: String, url: String): String = title.trim().ifEmpty { UrlDisplay.shortHost(url) }
}
