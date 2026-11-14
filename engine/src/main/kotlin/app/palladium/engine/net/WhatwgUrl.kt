package app.palladium.engine.net

/**
 * A URL as the WHATWG URL Standard defines it (the basic URL parser with state override, host parsing for domains, IPv4, IPv6 and opaque hosts,
 * percent-encode sets, serialization and the setters of the `URL` interface). Pure Kotlin, no java.net.URI: it accepts every scheme, so
 * `sveltekit-internal://`, `blob:`, `data:` and `about:blank` parse as in a browser. `URL` in scripts is a thin wrapper around it.
 */
class WhatwgUrl private constructor() {
    var scheme = ""; var username = ""; var password = ""
    var host: String? = null; var port: Int? = null
    /** The path of a hierarchical URL; empty for a URL with an opaque path. */
    var path = ArrayList<String>()
    /** Set for a URL whose path is opaque (`data:`, `mailto:`, `about:blank`). */
    var opaquePath: String? = null
    var query: String? = null; var fragment: String? = null

    val isSpecial get() = scheme in SPECIAL
    val hasOpaquePath get() = opaquePath != null
    private fun includesCredentials() = username.isNotEmpty() || password.isNotEmpty()
    private fun cannotHaveUsernamePasswordPort() = host == null || host == "" || scheme == "file"

    fun copy(): WhatwgUrl = WhatwgUrl().also { c ->
        c.scheme = scheme; c.username = username; c.password = password; c.host = host; c.port = port; c.path = ArrayList(path); c.opaquePath = opaquePath; c.query = query; c.fragment = fragment
    }

    // ---- serialization and the URL interface's getters

    fun pathString(): String = opaquePath ?: if (path.isEmpty()) "" else path.joinToString("") { "/$it" }

    fun href(excludeFragment: Boolean = false): String = buildString {
        append(scheme).append(':')
        if (host != null) {
            append("//")
            if (includesCredentials()) { append(username); if (password.isNotEmpty()) append(':').append(password); append('@') }
            append(host); port?.let { append(':').append(it) }
        } else if (opaquePath == null && path.size > 1 && path[0].isEmpty()) append("/.")
        append(pathString())
        query?.let { append('?').append(it) }
        if (!excludeFragment) fragment?.let { append('#').append(it) }
    }

    fun origin(): String = when {
        scheme == "blob" -> parse(pathString(), null)?.takeIf { it.scheme == "http" || it.scheme == "https" }?.origin() ?: "null"
        scheme in SPECIAL && scheme != "file" -> "$scheme://${hostWithPort()}"
        else -> "null"
    }
    fun hostWithPort(): String = (host ?: "") + (port?.let { ":$it" } ?: "")
    fun searchString() = query?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
    fun hashString() = fragment?.takeIf { it.isNotEmpty() }?.let { "#$it" } ?: ""
    override fun toString() = href()

    // ---- setters of the URL interface (each returns false when the standard says to throw or ignore)

    fun assignHref(v: String): WhatwgUrl? = parse(v, null)
    fun assignProtocol(v: String) { basicParse("$v:", null, this, State.SCHEME_START) }
    fun assignUsername(v: String) { if (cannotHaveUsernamePasswordPort()) return; username = encode(v, USERINFO) }
    fun assignPassword(v: String) { if (cannotHaveUsernamePasswordPort()) return; password = encode(v, USERINFO) }
    fun assignHost(v: String) { if (opaquePath != null) return; basicParse(v, null, this, State.HOST) }
    fun assignHostname(v: String) { if (opaquePath != null) return; basicParse(v, null, this, State.HOSTNAME) }
    fun assignPort(v: String) {
        if (cannotHaveUsernamePasswordPort()) return
        if (v.isEmpty()) port = null else basicParse(v, null, this, State.PORT)
    }
    fun assignPathname(v: String) { if (opaquePath != null) return; path = ArrayList(); basicParse(v, null, this, State.PATH_START) }
    fun assignSearch(v: String) {
        if (v.isEmpty()) { query = null; stripTrailingSpacesFromOpaquePath(); return }
        query = ""; basicParse(if (v.startsWith("?")) v.substring(1) else v, null, this, State.QUERY)
    }
    fun assignHash(v: String) {
        if (v.isEmpty()) { fragment = null; stripTrailingSpacesFromOpaquePath(); return }
        fragment = ""; basicParse(if (v.startsWith("#")) v.substring(1) else v, null, this, State.FRAGMENT)
    }
    /** Called when a `URLSearchParams` linked to this URL changes. */
    fun setQueryFromParams(serialized: String) {
        if (serialized.isEmpty()) { query = null; stripTrailingSpacesFromOpaquePath() } else query = serialized
    }
    private fun stripTrailingSpacesFromOpaquePath() {
        val p = opaquePath ?: return
        if (fragment != null || query != null) return
        opaquePath = p.trimEnd(' ')
    }

    private enum class State { SCHEME_START, SCHEME, NO_SCHEME, SPECIAL_RELATIVE_OR_AUTHORITY, PATH_OR_AUTHORITY, RELATIVE, RELATIVE_SLASH, SPECIAL_AUTHORITY_SLASHES,
        SPECIAL_AUTHORITY_IGNORE_SLASHES, AUTHORITY, HOST, HOSTNAME, PORT, FILE, FILE_SLASH, FILE_HOST, PATH_START, PATH, OPAQUE_PATH, QUERY, FRAGMENT }

    companion object {
        private val SPECIAL = mapOf("ftp" to 21, "file" to -1, "http" to 80, "https" to 443, "ws" to 80, "wss" to 443)
        private fun defaultPort(s: String): Int? = SPECIAL[s]?.takeIf { it >= 0 }

        // percent-encode sets
        private const val C0 = 0; private const val FRAG = 1; private const val QUERY = 2; private const val SPECIAL_QUERY = 3; private const val PATHSET = 4; private const val USERINFO = 5
        private fun inSet(c: Int, set: Int): Boolean {
            if (c <= 0x1F || c > 0x7E) return true
            if (set == C0) return false
            if (set == FRAG) return c == 0x20 || c == '"'.code || c == '<'.code || c == '>'.code || c == '`'.code
            if (c == 0x20 || c == '"'.code || c == '#'.code || c == '<'.code || c == '>'.code) return true
            if (set == QUERY) return false
            if (set == SPECIAL_QUERY) return c == '\''.code
            if (c == '?'.code || c == '`'.code || c == '{'.code || c == '}'.code) return true
            if (set == PATHSET) return false
            return c == '/'.code || c == ':'.code || c == ';'.code || c == '='.code || c == '@'.code || c == '['.code || c == '\\'.code || c == ']'.code || c == '^'.code || c == '|'.code
        }
        private const val HEX = "0123456789ABCDEF"
        private fun appendEncoded(sb: StringBuilder, cp: Int, set: Int) {
            if (!inSet(cp, set)) { sb.append(cp.toChar()); return }
            val bytes = String(Character.toChars(cp)).toByteArray(kotlin.text.Charsets.UTF_8)   // a lone surrogate was replaced with U+FFFD before
            for (b in bytes) { val v = b.toInt() and 0xFF; sb.append('%').append(HEX[v shr 4]).append(HEX[v and 15]) }
        }
        private fun codePoints(s: String): IntArray {
            val out = IntArray(s.length); var n = 0; var i = 0
            while (i < s.length) {
                val c = s[i]
                if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { out[n++] = Character.toCodePoint(c, s[i + 1]); i += 2 }
                else { out[n++] = if (Character.isSurrogate(c)) 0xFFFD else c.code; i++ }
            }
            return out.copyOf(n)
        }
        fun encode(s: String, set: Int): String { val sb = StringBuilder(); for (cp in codePoints(s)) appendEncoded(sb, cp, set); return sb.toString() }

        fun percentDecodeBytes(s: String): ByteArray {
            val src = s.toByteArray(kotlin.text.Charsets.UTF_8); val out = java.io.ByteArrayOutputStream(src.size); var i = 0
            while (i < src.size) {
                val b = src[i].toInt() and 0xFF
                if (b == '%'.code && i + 2 < src.size && hexv(src[i + 1]) >= 0 && hexv(src[i + 2]) >= 0) { out.write(hexv(src[i + 1]) * 16 + hexv(src[i + 2])); i += 3 }
                else { out.write(b); i++ }
            }
            return out.toByteArray()
        }
        private fun hexv(b: Byte): Int { val c = b.toInt().toChar(); return when (c) { in '0'..'9' -> c - '0'; in 'a'..'f' -> c - 'a' + 10; in 'A'..'F' -> c - 'A' + 10; else -> -1 } }
        private fun isAsciiAlpha(c: Int) = (c >= 'a'.code && c <= 'z'.code) || (c >= 'A'.code && c <= 'Z'.code)
        private fun isAsciiDigit(c: Int) = c >= '0'.code && c <= '9'.code
        private fun isHex(c: Int) = isAsciiDigit(c) || (c >= 'a'.code && c <= 'f'.code) || (c >= 'A'.code && c <= 'F'.code)

        // ---- hosts

        private fun forbiddenHost(c: Int) = c == 0 || c == 9 || c == 10 || c == 13 || c == 0x20 || c == '#'.code || c == '/'.code || c == ':'.code || c == '<'.code || c == '>'.code ||
            c == '?'.code || c == '@'.code || c == '['.code || c == '\\'.code || c == ']'.code || c == '^'.code || c == '|'.code
        private fun forbiddenDomain(c: Int) = forbiddenHost(c) || c <= 0x1F || c == '%'.code || c == 0x7F

        /** Host parser: the serialized host, or null on failure. */
        fun parseHost(input: String, isOpaque: Boolean): String? {
            if (input.startsWith("[")) {
                if (!input.endsWith("]")) return null
                val a = parseIPv6(input.substring(1, input.length - 1)) ?: return null
                return "[" + serializeIPv6(a) + "]"
            }
            if (isOpaque) {
                val cps = codePoints(input)
                if (cps.any { forbiddenHost(it) }) return null
                return encode(input, C0)
            }
            val domain = String(percentDecodeBytes(input), kotlin.text.Charsets.UTF_8)
            val ascii = domainToAscii(domain) ?: return null
            if (ascii.isEmpty() || codePoints(ascii).any { forbiddenDomain(it) }) return null
            if (endsInNumber(ascii)) { val v4 = parseIPv4(ascii) ?: return null; return serializeIPv4(v4) }
            return ascii
        }
        private fun domainToAscii(d: String): String? {
            if (d.all { it.code < 0x80 }) {
                val l = d.lowercase()
                if (!l.split('.').any { it.startsWith("xn--") }) return l
                return try { java.net.IDN.toASCII(l, java.net.IDN.ALLOW_UNASSIGNED).lowercase() } catch (e: Exception) { null }
            }
            return try {
                val mapped = java.text.Normalizer.normalize(d, java.text.Normalizer.Form.NFKC).replace('。', '.').replace('．', '.').replace('｡', '.')
                java.net.IDN.toASCII(mapped, java.net.IDN.ALLOW_UNASSIGNED).lowercase()
            } catch (e: Exception) { null }
        }
        private fun endsInNumber(s: String): Boolean {
            val parts = s.split('.').toMutableList()
            if (parts.last().isEmpty()) { if (parts.size == 1) return false; parts.removeAt(parts.size - 1) }
            val last = parts.last()
            if (last.isNotEmpty() && last.all { it in '0'..'9' }) return true
            return parseIPv4Number(last) != null
        }
        private fun parseIPv4Number(s0: String): Long? {
            if (s0.isEmpty()) return null
            var s = s0; var radix = 10
            if (s.length >= 2 && (s.startsWith("0x") || s.startsWith("0X"))) { s = s.substring(2); radix = 16 }
            else if (s.length >= 2 && s[0] == '0') { s = s.substring(1); radix = 8 }
            if (s.isEmpty()) return 0
            for (ch in s) { if (Character.digit(ch, radix) < 0 || ch.code > 127) return null }
            return try { java.math.BigInteger(s, radix).let { if (it.bitLength() > 62) Long.MAX_VALUE else it.toLong() } } catch (e: Exception) { null }
        }
        private fun parseIPv4(s: String): Long? {
            val parts = s.split('.').toMutableList()
            if (parts.last().isEmpty() && parts.size > 1) parts.removeAt(parts.size - 1)
            if (parts.size > 4) return null
            val nums = ArrayList<Long>()
            for (p in parts) nums.add(parseIPv4Number(p) ?: return null)
            for (i in 0 until nums.size - 1) if (nums[i] > 255) return null
            var limit = 1L; repeat(5 - nums.size) { limit *= 256 }
            if (nums.last() >= limit) return null
            var ipv4 = nums.last()
            for (i in 0 until nums.size - 1) { var m = 1L; repeat(3 - i) { m *= 256 }; ipv4 += nums[i] * m }
            return ipv4
        }
        private fun serializeIPv4(a: Long) = "${(a shr 24) and 255}.${(a shr 16) and 255}.${(a shr 8) and 255}.${a and 255}"

        private fun parseIPv6(s: String): IntArray? {
            val addr = IntArray(8); var piece = 0; var compress = -1; var p = 0; val n = s.length
            fun c(i: Int): Int = if (i < n) s[i].code else -1
            if (c(p) == ':'.code) { if (c(p + 1) != ':'.code) return null; p += 2; piece++; compress = piece }
            while (c(p) != -1) {
                if (piece == 8) return null
                if (c(p) == ':'.code) { if (compress != -1) return null; p++; piece++; compress = piece; continue }
                var value = 0; var length = 0
                while (length < 4 && c(p) != -1 && isHex(c(p))) { value = value * 16 + Character.digit(c(p), 16); p++; length++ }
                if (c(p) == '.'.code) {
                    if (length == 0) return null
                    p -= length
                    if (piece > 6) return null
                    var seen = 0
                    while (c(p) != -1) {
                        var v4 = -1
                        if (seen > 0) { if (c(p) == '.'.code && seen < 4) p++ else return null }
                        if (c(p) == -1 || !isAsciiDigit(c(p))) return null
                        while (c(p) != -1 && isAsciiDigit(c(p))) {
                            val num = c(p) - '0'.code
                            if (v4 == -1) v4 = num else if (v4 == 0) return null else v4 = v4 * 10 + num
                            if (v4 > 255) return null
                            p++
                        }
                        addr[piece] = addr[piece] * 0x100 + v4
                        seen++
                        if (seen == 2 || seen == 4) piece++
                    }
                    if (seen != 4) return null
                    break
                } else if (c(p) == ':'.code) { p++; if (c(p) == -1) return null }
                else if (c(p) != -1) return null
                addr[piece] = value; piece++
            }
            if (compress != -1) {
                var swaps = piece - compress; piece = 7
                while (piece != 0 && swaps > 0) { val t = addr[compress + swaps - 1]; addr[compress + swaps - 1] = addr[piece]; addr[piece] = t; piece--; swaps-- }
            } else if (piece != 8) return null
            return addr
        }
        private fun serializeIPv6(a: IntArray): String {
            var best = -1; var bestLen = 1; var i = 0
            while (i < 8) {
                if (a[i] != 0) { i++; continue }
                var j = i; while (j < 8 && a[j] == 0) j++
                if (j - i > bestLen) { best = i; bestLen = j - i }
                i = j
            }
            val sb = StringBuilder(); var ignore0 = false
            for (k in 0 until 8) {
                if (ignore0 && a[k] == 0) continue else if (ignore0) ignore0 = false
                if (best == k) { sb.append(if (k == 0) "::" else ":"); ignore0 = true; continue }
                sb.append(Integer.toHexString(a[k])); if (k != 7) sb.append(':')
            }
            return sb.toString()
        }

        // ---- the parser

        /** Parses [input] against [base]; null on failure. */
        fun parse(input: String, base: WhatwgUrl?): WhatwgUrl? = basicParse(input, base, null, null)

        fun canParse(input: String, base: String?): Boolean {
            val b = if (base != null) parse(base, null) ?: return false else null
            return parse(input, b) != null
        }

        private fun isWindowsDriveLetter(s: String) = s.length == 2 && isAsciiAlpha(s[0].code) && (s[1] == ':' || s[1] == '|')
        private fun isNormalizedDriveLetter(s: String) = s.length == 2 && isAsciiAlpha(s[0].code) && s[1] == ':'
        private fun startsWithDriveLetter(cps: IntArray, p: Int): Boolean {
            if (cps.size - p < 2) return false
            if (!isAsciiAlpha(cps[p]) || (cps[p + 1] != ':'.code && cps[p + 1] != '|'.code)) return false
            if (cps.size - p == 2) return true
            val c = cps[p + 2]; return c == '/'.code || c == '\\'.code || c == '?'.code || c == '#'.code
        }
        private fun isSingleDot(s: String) = s == "." || s.equals("%2e", true)
        private fun isDoubleDot(s: String) = s == ".." || s.equals(".%2e", true) || s.equals("%2e.", true) || s.equals("%2e%2e", true)
        private fun shorten(url: WhatwgUrl) {
            if (url.scheme == "file" && url.path.size == 1 && isNormalizedDriveLetter(url.path[0])) return
            if (url.path.isNotEmpty()) url.path.removeAt(url.path.size - 1)
        }

        private fun basicParse(rawInput: String, base: WhatwgUrl?, urlIn: WhatwgUrl?, override: State?): WhatwgUrl? {
            val url = urlIn ?: WhatwgUrl()
            var input = rawInput
            if (urlIn == null) {
                var s = 0; var e = input.length
                while (s < e && input[s].code <= 0x20) s++
                while (e > s && input[e - 1].code <= 0x20) e--
                input = input.substring(s, e)
            }
            if (input.any { it == '\t' || it == '\n' || it == '\r' }) input = input.filter { it != '\t' && it != '\n' && it != '\r' }
            var state = override ?: State.SCHEME_START
            val cps = codePoints(input); val n = cps.size
            val buffer = StringBuilder()
            var atSign = false; var inBrackets = false; var passwordToken = false
            var p = 0
            fun cAt(i: Int) = if (i in 0 until n) cps[i] else -1   // -1 is EOF
            while (true) {
                val c = cAt(p)
                when (state) {
                    State.SCHEME_START -> {
                        if (c != -1 && isAsciiAlpha(c)) { buffer.append(c.toChar().lowercaseChar()); state = State.SCHEME }
                        else if (override == null) { state = State.NO_SCHEME; p-- }
                        else return null
                    }
                    State.SCHEME -> {
                        if (c != -1 && (isAsciiAlpha(c) || isAsciiDigit(c) || c == '+'.code || c == '-'.code || c == '.'.code)) buffer.append(c.toChar().lowercaseChar())
                        else if (c == ':'.code) {
                            val b = buffer.toString()
                            if (override != null) {
                                if ((url.scheme in SPECIAL) != (b in SPECIAL)) return url
                                if ((url.includesCredentials() || url.port != null) && b == "file") return url
                                if (url.scheme == "file" && url.host == "") return url
                            }
                            url.scheme = b
                            if (override != null) { if (url.port == defaultPort(url.scheme)) url.port = null; return url }
                            buffer.setLength(0)
                            if (url.scheme == "file") state = State.FILE
                            else if (url.isSpecial && base != null && base.scheme == url.scheme) state = State.SPECIAL_RELATIVE_OR_AUTHORITY
                            else if (url.isSpecial) state = State.SPECIAL_AUTHORITY_SLASHES
                            else if (cAt(p + 1) == '/'.code) { state = State.PATH_OR_AUTHORITY; p++ }
                            else { url.opaquePath = ""; state = State.OPAQUE_PATH }
                        } else if (override == null) { buffer.setLength(0); state = State.NO_SCHEME; p = -1 }
                        else return null
                    }
                    State.NO_SCHEME -> {
                        if (base == null || (base.opaquePath != null && c != '#'.code)) return null
                        else if (base.opaquePath != null && c == '#'.code) {
                            url.scheme = base.scheme; url.path = ArrayList(base.path); url.opaquePath = base.opaquePath; url.query = base.query; url.fragment = ""; state = State.FRAGMENT
                        } else if (base.scheme != "file") { state = State.RELATIVE; p-- }
                        else { state = State.FILE; p-- }
                    }
                    State.SPECIAL_RELATIVE_OR_AUTHORITY -> {
                        if (c == '/'.code && cAt(p + 1) == '/'.code) { state = State.SPECIAL_AUTHORITY_IGNORE_SLASHES; p++ } else { state = State.RELATIVE; p-- }
                    }
                    State.PATH_OR_AUTHORITY -> { if (c == '/'.code) state = State.AUTHORITY else { state = State.PATH; p-- } }
                    State.RELATIVE -> {
                        url.scheme = base!!.scheme
                        if (c == '/'.code) state = State.RELATIVE_SLASH
                        else if (url.isSpecial && c == '\\'.code) state = State.RELATIVE_SLASH
                        else {
                            url.username = base.username; url.password = base.password; url.host = base.host; url.port = base.port; url.path = ArrayList(base.path); url.query = base.query
                            if (c == '?'.code) { url.query = ""; state = State.QUERY }
                            else if (c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                            else if (c != -1) { url.query = null; shorten(url); state = State.PATH; p-- }
                        }
                    }
                    State.RELATIVE_SLASH -> {
                        if (url.isSpecial && (c == '/'.code || c == '\\'.code)) state = State.SPECIAL_AUTHORITY_IGNORE_SLASHES
                        else if (c == '/'.code) state = State.AUTHORITY
                        else { url.username = base!!.username; url.password = base.password; url.host = base.host; url.port = base.port; state = State.PATH; p-- }
                    }
                    State.SPECIAL_AUTHORITY_SLASHES -> {
                        if (c == '/'.code && cAt(p + 1) == '/'.code) { state = State.SPECIAL_AUTHORITY_IGNORE_SLASHES; p++ } else { state = State.SPECIAL_AUTHORITY_IGNORE_SLASHES; p-- }
                    }
                    State.SPECIAL_AUTHORITY_IGNORE_SLASHES -> { if (c != '/'.code && c != '\\'.code) { state = State.AUTHORITY; p-- } }
                    State.AUTHORITY -> {
                        if (c == '@'.code) {
                            if (atSign) buffer.insert(0, "%40")
                            atSign = true
                            for (cp in codePoints(buffer.toString())) {
                                if (cp == ':'.code && !passwordToken) { passwordToken = true; continue }
                                val sb = StringBuilder(); appendEncoded(sb, cp, USERINFO)
                                if (passwordToken) url.password += sb else url.username += sb
                            }
                            buffer.setLength(0)
                        } else if (c == -1 || c == '/'.code || c == '?'.code || c == '#'.code || (url.isSpecial && c == '\\'.code)) {
                            if (atSign && buffer.isEmpty()) return null
                            p -= codePoints(buffer.toString()).size + 1
                            buffer.setLength(0); state = State.HOST
                        } else buffer.appendCodePoint(c)
                    }
                    State.HOST, State.HOSTNAME -> {
                        if (override != null && url.scheme == "file") { p--; state = State.FILE_HOST }
                        else if (c == ':'.code && !inBrackets) {
                            if (buffer.isEmpty()) return null
                            if (override == State.HOSTNAME) return null
                            url.host = parseHost(buffer.toString(), !url.isSpecial) ?: return null
                            buffer.setLength(0); state = State.PORT
                        } else if (c == -1 || c == '/'.code || c == '?'.code || c == '#'.code || (url.isSpecial && c == '\\'.code)) {
                            p--
                            if (url.isSpecial && buffer.isEmpty()) return null
                            else if (override != null && buffer.isEmpty() && (url.includesCredentials() || url.port != null)) return null
                            url.host = parseHost(buffer.toString(), !url.isSpecial) ?: return null
                            buffer.setLength(0); state = State.PATH_START
                            if (override != null) return url
                        } else { if (c == '['.code) inBrackets = true; if (c == ']'.code) inBrackets = false; buffer.appendCodePoint(c) }
                    }
                    State.PORT -> {
                        if (c != -1 && isAsciiDigit(c)) buffer.append(c.toChar())
                        else if (c == -1 || c == '/'.code || c == '?'.code || c == '#'.code || (url.isSpecial && c == '\\'.code) || override != null) {
                            if (buffer.isNotEmpty()) {
                                val port = buffer.toString().trimStart('0').ifEmpty { "0" }.let { if (it.length > 5) return null else it.toInt() }
                                if (port > 65535) return null
                                url.port = if (port == defaultPort(url.scheme)) null else port
                                buffer.setLength(0)
                                if (override != null) return url
                            }
                            if (override != null) return null
                            state = State.PATH_START; p--
                        } else return null
                    }
                    State.FILE -> {
                        url.scheme = "file"; url.host = ""
                        if (c == '/'.code || c == '\\'.code) state = State.FILE_SLASH
                        else if (base != null && base.scheme == "file") {
                            url.host = base.host; url.path = ArrayList(base.path); url.query = base.query
                            if (c == '?'.code) { url.query = ""; state = State.QUERY }
                            else if (c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                            else if (c != -1) {
                                url.query = null
                                if (!startsWithDriveLetter(cps, p)) shorten(url) else url.path = ArrayList()
                                state = State.PATH; p--
                            }
                        } else { state = State.PATH; p-- }
                    }
                    State.FILE_SLASH -> {
                        if (c == '/'.code || c == '\\'.code) state = State.FILE_HOST
                        else {
                            if (base != null && base.scheme == "file") {
                                url.host = base.host
                                if (!startsWithDriveLetter(cps, p) && base.path.isNotEmpty() && isNormalizedDriveLetter(base.path[0])) url.path.add(base.path[0])
                            }
                            state = State.PATH; p--
                        }
                    }
                    State.FILE_HOST -> {
                        if (c == -1 || c == '/'.code || c == '\\'.code || c == '?'.code || c == '#'.code) {
                            p--
                            if (override == null && isWindowsDriveLetter(buffer.toString())) state = State.PATH
                            else if (buffer.isEmpty()) {
                                url.host = ""
                                if (override != null) return url
                                state = State.PATH_START
                            } else {
                                var h = parseHost(buffer.toString(), !url.isSpecial) ?: return null
                                if (h == "localhost") h = ""
                                url.host = h
                                if (override != null) return url
                                buffer.setLength(0); state = State.PATH_START
                            }
                        } else buffer.appendCodePoint(c)
                    }
                    State.PATH_START -> {
                        if (url.isSpecial) { state = State.PATH; if (c != '/'.code && c != '\\'.code) p-- }
                        else if (override == null && c == '?'.code) { url.query = ""; state = State.QUERY }
                        else if (override == null && c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                        else if (c != -1) { state = State.PATH; if (c != '/'.code) p-- }
                        else if (override != null && url.host == null) url.path.add("")
                    }
                    State.PATH -> {
                        if (c == -1 || c == '/'.code || (url.isSpecial && c == '\\'.code) || (override == null && (c == '?'.code || c == '#'.code))) {
                            val b = buffer.toString()
                            val slash = c == '/'.code || (url.isSpecial && c == '\\'.code)
                            if (isDoubleDot(b)) { shorten(url); if (!slash) url.path.add("") }
                            else if (isSingleDot(b) && !slash) url.path.add("")
                            else if (!isSingleDot(b)) {
                                var seg = b
                                if (url.scheme == "file" && url.path.isEmpty() && isWindowsDriveLetter(seg)) seg = seg.substring(0, 1) + ":"
                                url.path.add(seg)
                            }
                            buffer.setLength(0)
                            if (c == '?'.code) { url.query = ""; state = State.QUERY }
                            if (c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                        } else appendEncoded(buffer, c, PATHSET)
                    }
                    State.OPAQUE_PATH -> {
                        if (c == '?'.code) { url.query = ""; state = State.QUERY }
                        else if (c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                        else if (c != -1) { val sb = StringBuilder(url.opaquePath!!); appendEncoded(sb, c, C0); url.opaquePath = sb.toString() }
                    }
                    State.QUERY -> {
                        if ((override == null && c == '#'.code) || c == -1) {
                            val set = if (url.isSpecial) SPECIAL_QUERY else QUERY
                            val sb = StringBuilder(url.query ?: "")
                            for (cp in codePoints(buffer.toString())) appendEncoded(sb, cp, set)
                            url.query = sb.toString(); buffer.setLength(0)
                            if (c == '#'.code) { url.fragment = ""; state = State.FRAGMENT }
                        } else if (c != -1) buffer.appendCodePoint(c)
                    }
                    State.FRAGMENT -> {
                        if (c != -1) { val sb = StringBuilder(url.fragment ?: ""); appendEncoded(sb, c, FRAG); url.fragment = sb.toString() }
                    }
                }
                if (p >= n) break
                p++
            }
            return url
        }
    }
}
