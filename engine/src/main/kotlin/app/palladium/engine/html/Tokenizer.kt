package app.palladium.engine.html

sealed class Token {
    data class Doctype(val name: String) : Token()
    class StartTag(val name: String, val attrs: LinkedHashMap<String, String>, val selfClosing: Boolean) : Token()
    data class EndTag(val name: String) : Token()
    data class Chars(val data: String) : Token()
    data class Comment(val data: String) : Token()
    object EOF : Token()
}

/** HTML tokenizer producing tokens lazily; the tree builder can switch raw-text modes. */
class Tokenizer(private val s: String) {
    private var i = 0
    /** When non-null, we are inside a raw text element and only the matching end tag terminates. */
    var rawTextEnd: String? = null
    var rawIsRcdata = false

    fun next(): Token {
        if (i >= s.length) return Token.EOF
        rawTextEnd?.let { return rawText(it) }
        if (s[i] != '<') return chars()
        val c1 = s.getOrElse(i + 1) { ' ' }
        return when {
            c1 == '!' -> markupDecl()
            c1 == '/' -> endTag()
            c1.isLetter() -> startTag()
            c1 == '?' -> { val e = s.indexOf('>', i); val d = s.substring(i + 1, if (e < 0) s.length else e); i = if (e < 0) s.length else e + 1; Token.Comment(d) }
            else -> { i++; Token.Chars("<") }
        }
    }

    private fun chars(): Token {
        val sb = StringBuilder()
        while (i < s.length && s[i] != '<') {
            val c = s[i]
            if (c == '&') {
                val r = Entities.decode(s, i, false)
                if (r != null) { sb.append(r.first); i += r.second; continue }
            }
            if (c == '\u0000') { i++; continue }
            if (c == '\r') { sb.append('\n'); i++; if (i < s.length && s[i] == '\n') i++; continue }
            sb.append(c); i++
        }
        return Token.Chars(sb.toString())
    }

    private fun rawText(tag: String): Token {
        var j = i
        while (true) {
            val k = s.indexOf("</", j)
            if (k < 0) { val t = s.substring(i); i = s.length; rawTextEnd = null; return text(t) }
            if (s.regionMatches(k + 2, tag, 0, tag.length, ignoreCase = true) &&
                (k + 2 + tag.length >= s.length || s[k + 2 + tag.length].let { it == '>' || it == '/' || it.isWhitespace() })) {
                if (k == i) { rawTextEnd = null; return endTag() }
                val t = s.substring(i, k); i = k; return text(t)
            }
            j = k + 2
        }
    }
    private fun text(t: String): Token {
        if (!rawIsRcdata) return Token.Chars(t.replace("\r\n", "\n"))
        val sb = StringBuilder(); var p = 0
        while (p < t.length) { if (t[p] == '&') { val r = Entities.decode(t, p, false); if (r != null) { sb.append(r.first); p += r.second; continue } }; sb.append(t[p]); p++ }
        return Token.Chars(sb.toString().replace("\r\n", "\n"))
    }

    private fun markupDecl(): Token {
        if (s.startsWith("<!--", i)) {
            var e = s.indexOf("-->", i + 4)
            val body: String
            if (s.startsWith("<!-->", i)) { i += 5; return Token.Comment("") }
            if (e < 0) { body = s.substring(i + 4); i = s.length } else { body = s.substring(i + 4, e); i = e + 3 }
            return Token.Comment(body)
        }
        if (s.regionMatches(i, "<!doctype", 0, 9, true)) {
            val e = s.indexOf('>', i).let { if (it < 0) s.length else it }
            val body = s.substring(i + 9, e).trim()
            i = minOf(e + 1, s.length)
            return Token.Doctype(body.substringBefore(' ').lowercase())
        }
        if (s.startsWith("<![CDATA[", i)) {
            val e = s.indexOf("]]>", i)
            val t = s.substring(i + 9, if (e < 0) s.length else e); i = if (e < 0) s.length else e + 3
            return Token.Chars(t)
        }
        val e = s.indexOf('>', i); val d = s.substring(i + 2, if (e < 0) s.length else e); i = if (e < 0) s.length else e + 1
        return Token.Comment(d)
    }

    private fun endTag(): Token {
        var j = i + 2
        if (j >= s.length || !s[j].isLetter()) {
            val e = s.indexOf('>', i); val d = s.substring(i + 2, if (e < 0) s.length else e); i = if (e < 0) s.length else e + 1
            return if (j < s.length && s[j] == '>') Token.Chars("") else Token.Comment(d)
        }
        val st = j
        while (j < s.length && !s[j].isWhitespace() && s[j] != '>' && s[j] != '/') j++
        val name = s.substring(st, j).lowercase()
        val e = s.indexOf('>', j)
        i = if (e < 0) s.length else e + 1
        return Token.EndTag(name)
    }

    private fun startTag(): Token {
        var j = i + 1
        val st = j
        while (j < s.length && !s[j].isWhitespace() && s[j] != '>' && s[j] != '/') j++
        val name = s.substring(st, j).lowercase()
        val attrs = LinkedHashMap<String, String>()
        var selfClosing = false
        while (j < s.length) {
            while (j < s.length && (s[j].isWhitespace())) j++
            if (j >= s.length) break
            if (s[j] == '>') { j++; break }
            if (s[j] == '/') { if (j + 1 < s.length && s[j + 1] == '>') selfClosing = true; j++; continue }
            val ns = j
            j++
            while (j < s.length && !s[j].isWhitespace() && s[j] != '=' && s[j] != '>' && s[j] != '/') j++
            val an = s.substring(ns, j).lowercase()
            while (j < s.length && s[j].isWhitespace()) j++
            var v = ""
            if (j < s.length && s[j] == '=') {
                j++
                while (j < s.length && s[j].isWhitespace()) j++
                if (j < s.length && (s[j] == '"' || s[j] == '\'')) {
                    val q = s[j]; j++
                    val sb = StringBuilder()
                    while (j < s.length && s[j] != q) {
                        if (s[j] == '&') { val r = Entities.decode(s, j, true); if (r != null) { sb.append(r.first); j += r.second; continue } }
                        sb.append(s[j]); j++
                    }
                    j++
                    v = sb.toString()
                } else {
                    val sb = StringBuilder()
                    while (j < s.length && !s[j].isWhitespace() && s[j] != '>') {
                        if (s[j] == '&') { val r = Entities.decode(s, j, true); if (r != null) { sb.append(r.first); j += r.second; continue } }
                        sb.append(s[j]); j++
                    }
                    v = sb.toString()
                }
            }
            if (an !in attrs) attrs[an] = v
        }
        i = j
        return Token.StartTag(name, attrs, selfClosing)
    }
}
