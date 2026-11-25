package app.palladium.engine.net

import java.net.URI

/**
 * The rules a browser applies to the headers it adds to a request, so that servers see what they see from a mainstream browser:
 * `Referer` by Referrer-Policy, `Sec-Fetch-*`, `Origin`, the site (for SameSite cookies) and the client hints that go with a Chromium-style User-Agent.
 */
object RequestPolicy {
    /** `scheme://host[:port]` of [url], or "null" (an opaque origin: about:, data:, unparsable). */
    fun origin(url: String?): String {
        val m = if (url == null) null else AUTHORITY.find(url) ?: return "null"
        m ?: return "null"
        return "${m.groupValues[1].lowercase()}://${m.groupValues[2].substringAfterLast('@').lowercase()}"
    }
    private val AUTHORITY = Regex("^(https?)://([^/?#]*)", RegexOption.IGNORE_CASE)

    // ------------------------------------------------------------------ sites
    private val SECOND_LEVEL = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go", "gob", "nom", "ltd", "plc", "sch")
    /** Suffixes under which anyone can register a name (a small part of the public suffix list: the busiest hosting ones). */
    private val PRIVATE_SUFFIXES = setOf("github.io", "gitlab.io", "blogspot.com", "appspot.com", "herokuapp.com", "vercel.app", "netlify.app", "pages.dev", "workers.dev", "web.app", "firebaseapp.com", "azurewebsites.net", "cloudfront.net", "s3.amazonaws.com", "myshopify.com", "wordpress.com")

    /** The registrable domain ("eTLD+1") of [host], by a short heuristic instead of the public suffix list (an IP address or one label stands for itself). */
    fun registrableDomain(host: String): String {
        val h = host.lowercase().trimEnd('.')
        if (h.isEmpty() || h.startsWith("[") || h.all { it.isDigit() || it == '.' }) return h
        val labels = h.split('.')
        if (labels.size <= 2) return h
        val last2 = labels.takeLast(2).joinToString(".")
        if (last2 in PRIVATE_SUFFIXES) return labels.takeLast(3).joinToString(".")
        val tld = labels.last(); val sld = labels[labels.size - 2]
        return if (tld.length == 2 && sld in SECOND_LEVEL) labels.takeLast(3).joinToString(".") else last2
    }

    private fun schemeOf(u: String) = u.substringBefore(':').lowercase()
    private fun hostOf(u: String): String? = AUTHORITY.find(u)?.groupValues?.get(2)?.substringAfterLast('@')?.let { a -> if (a.startsWith("[")) a.substringBefore(']') + "]" else a.substringBefore(':') }?.lowercase()?.ifEmpty { null }

    fun sameOrigin(a: String, b: String): Boolean = origin(a).let { it != "null" && it == origin(b) }

    /** Same scheme and same registrable domain (what `Sec-Fetch-Site: same-site` and SameSite cookies mean). */
    fun sameSite(a: String, b: String): Boolean {
        val ha = hostOf(a) ?: return false; val hb = hostOf(b) ?: return false
        return schemeOf(a) == schemeOf(b) && registrableDomain(ha) == registrableDomain(hb)
    }

    /** `Sec-Fetch-Site` for a request to [url] made by the document at [initiator] (null: the user, from the address bar or a bookmark). */
    fun fetchSite(initiator: String?, url: String): String = when {
        initiator == null -> "none"
        sameOrigin(initiator, url) -> "same-origin"
        sameSite(initiator, url) -> "same-site"
        else -> "cross-site"
    }

    // ------------------------------------------------------------------ referrer
    private val POLICIES = setOf("no-referrer", "no-referrer-when-downgrade", "same-origin", "origin", "strict-origin", "origin-when-cross-origin", "strict-origin-when-cross-origin", "unsafe-url")

    /** The policy a `Referrer-Policy` header or a `<meta name=referrer>` value sets: the last token it knows (the spec lets a page list fallbacks), "" if none. */
    fun parsePolicy(value: String?): String = value?.split(',')?.map { it.trim().lowercase() }?.lastOrNull { it in POLICIES } ?: ""

    /**
     * The `Referer` a request to [target] carries when made from the document at [referrer], by [policy] ("" is the default of every current
     * browser, strict-origin-when-cross-origin); null when none is sent. The fragment and credentials are never sent; a referrer over 4096 characters is cut to its origin.
     */
    fun referer(referrer: String?, target: String, policy: String = ""): String? {
        if (referrer.isNullOrEmpty()) return null
        val rs = schemeOf(referrer)
        if (rs != "http" && rs != "https") return null
        val noFragment = referrer.substringBefore('#')
        val full = AUTHORITY.find(noFragment)?.let { m -> m.groupValues[2].substringBeforeLast('@', "").let { u -> if (u.isEmpty()) noFragment else noFragment.replaceFirst("$u@", "") } } ?: noFragment
        val org = origin(referrer).let { if (it == "null") return null else "$it/" }
        val downgrade = rs == "https" && schemeOf(target) == "http" && hostOf(target).let { it != "localhost" && it != "127.0.0.1" }
        val same = sameOrigin(referrer, target)
        val send = when (policy.ifEmpty { "strict-origin-when-cross-origin" }) {
            "no-referrer" -> null
            "no-referrer-when-downgrade" -> if (downgrade) null else full
            "same-origin" -> if (same) full else null
            "origin" -> org
            "strict-origin" -> if (downgrade) null else org
            "origin-when-cross-origin" -> if (same) full else org
            "unsafe-url" -> full
            else -> if (same) full else if (downgrade) null else org
        } ?: return null
        return if (send.length > 4096) org else send
    }

    // ------------------------------------------------------------------ client hints
    /** The User-Agent's Chromium major version, or null when the UA doesn't claim to be Chromium-based (then no client hints are sent: nothing is faked). */
    fun chromeMajor(userAgent: String): Int? = Regex("Chrome/(\\d+)").find(userAgent)?.groupValues?.get(1)?.toIntOrNull()
    fun isMobile(userAgent: String) = userAgent.contains(" Mobile")
    fun platformName(userAgent: String) = if (userAgent.contains("Android")) "Android" else "Linux"
    /** `Sec-CH-UA`: the Chromium brand, a deliberately odd brand (so that servers don't match on a fixed list) and our own. */
    fun secChUa(major: Int, full: Boolean = false): String =
        if (full) "\"Chromium\";v=\"$major.0.0.0\", \"Not=A?Brand\";v=\"24.0.0.0\", \"Palladium\";v=\"0.1\"" else "\"Chromium\";v=\"$major\", \"Not=A?Brand\";v=\"24\", \"Palladium\";v=\"0\""
}
