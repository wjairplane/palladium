package app.palladium.engine.js

import app.palladium.engine.layout.UrlUtil

/** A module specifier that could not be resolved (a bare name without an import map entry, a blocked entry, a bad URL): becomes a TypeError. */
class ResolveError(message: String) : RuntimeException(message)

/**
 * An import map (`<script type=importmap>`): `imports` and `scopes` as in the HTML standard's "resolve a module specifier". Not
 * implemented: `integrity`, multiple maps merging (the page keeps the first, as before a module is loaded), `import()` of data: URLs
 * with a base.
 */
class ImportMap private constructor(private val imports: Map<String, String?>, private val scopes: List<Pair<String, Map<String, String?>>>) {
    companion object {
        val EMPTY = ImportMap(emptyMap(), emptyList())
        private val schemeRe = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        private val special = setOf("http", "https", "ftp", "ws", "wss", "file")

        /** The URL [spec] names if it is URL-like (absolute, or starting with `/`, `./`, `../`) resolved against [base]; null for a bare name. */
        fun asUrl(spec: String, base: String): String? {
            if (schemeRe.containsMatchIn(spec)) return UrlUtil.resolve(base, spec)
            if (spec.startsWith("/") || spec.startsWith("./") || spec.startsWith("../")) return UrlUtil.resolve(base, spec)
            return null
        }

        /** Parse [json] (the text of an import map script) with [baseUrl] the document's URL; throws [IllegalArgumentException] if it isn't a valid import map. */
        fun parse(json: String, baseUrl: String): ImportMap {
            val top = MiniJson(json).value() as? Map<*, *> ?: throw IllegalArgumentException("an import map must be a JSON object")
            val imps = top["imports"]; val scs = top["scopes"]
            if (imps != null && imps !is Map<*, *>) throw IllegalArgumentException("\"imports\" must be an object")
            if (scs != null && scs !is Map<*, *>) throw IllegalArgumentException("\"scopes\" must be an object")
            fun norm(m: Map<*, *>): Map<String, String?> {
                val out = HashMap<String, String?>()
                for ((k, v) in m) {
                    val key = asUrl(k as String, baseUrl) ?: k
                    out[key] = if (v is String) asUrl(v, baseUrl) else null
                }
                return out
            }
            val scopeList = ArrayList<Pair<String, Map<String, String?>>>()
            if (scs is Map<*, *>) for ((k, v) in scs) {
                if (v !is Map<*, *>) throw IllegalArgumentException("a scope must be an object")
                scopeList.add(UrlUtil.resolve(baseUrl, k as String) to norm(v))
            }
            scopeList.sortByDescending { it.first }
            return ImportMap(if (imps is Map<*, *>) norm(imps) else emptyMap(), scopeList)
        }
    }

    private fun match(spec: String, asUrl: String?, map: Map<String, String?>): String? {
        map[spec]?.let { return it }
        if (spec in map) throw ResolveError("Blocked by import map: \"$spec\"")
        val special = asUrl == null || Companion.special.contains(asUrl.substringBefore(':'))
        for (key in map.keys.filter { it.endsWith("/") }.sortedByDescending { it.length }) {
            if (special && spec.startsWith(key)) {
                val v = map[key] ?: throw ResolveError("Blocked by import map: \"$key\"")
                val r = UrlUtil.resolve(v, spec.substring(key.length))
                if (!r.startsWith(v)) throw ResolveError("Import map: \"$spec\" backtracks out of the \"$key\" prefix")
                return r
            }
        }
        return null
    }

    /** The URL [specifier] stands for in a module at [referrer]; throws [ResolveError]. */
    fun resolve(specifier: String, referrer: String): String {
        val url = asUrl(specifier, referrer)
        val norm = url ?: specifier
        for ((prefix, map) in scopes) if (prefix == referrer || (prefix.endsWith("/") && referrer.startsWith(prefix))) match(norm, url, map)?.let { return it }
        match(norm, url, imports)?.let { return it }
        return url ?: throw ResolveError("Failed to resolve module specifier \"$specifier\". Relative references must start with either \"/\", \"./\", or \"../\".")
    }
}

/** Just enough JSON for import maps. */
private class MiniJson(val s: String) {
    var i = 0
    fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    fun value(): Any? { val v = v(); ws(); if (i != s.length) throw IllegalArgumentException("unexpected data after the JSON value"); return v }
    private fun v(): Any? {
        ws()
        if (i >= s.length) throw IllegalArgumentException("unexpected end of JSON")
        return when (val c = s[i]) {
            '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws(); if (s.getOrNull(i) == '}') { i++; return m }
                while (true) { ws(); val k = str(); ws(); expect(':'); m[k] = v(); ws(); if (s.getOrNull(i) == ',') { i++; continue }; expect('}'); break }; m }
            '[' -> { i++; val l = ArrayList<Any?>(); ws(); if (s.getOrNull(i) == ']') { i++; return l }
                while (true) { l.add(v()); ws(); if (s.getOrNull(i) == ',') { i++; continue }; expect(']'); break }; l }
            '"' -> str()
            else -> { val st = i; while (i < s.length && (s[i].isLetterOrDigit() || s[i] in "+-.")) i++; val t = s.substring(st, i); if (t.isEmpty()) throw IllegalArgumentException("unexpected '$c' in JSON"); when (t) { "true" -> true; "false" -> false; "null" -> null; else -> t.toDoubleOrNull() ?: throw IllegalArgumentException("bad JSON value '$t'") } }
        }
    }
    private fun expect(c: Char) { if (s.getOrNull(i) != c) throw IllegalArgumentException("expected '$c' in JSON"); i++ }
    private fun str(): String {
        expect('"'); val sb = StringBuilder()
        while (true) {
            if (i >= s.length) throw IllegalArgumentException("unterminated string")
            val c = s[i++]
            if (c == '"') return sb.toString()
            if (c == '\\') { when (val e = s[i++]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }; else -> sb.append(e) } } else sb.append(c)
        }
    }
}
