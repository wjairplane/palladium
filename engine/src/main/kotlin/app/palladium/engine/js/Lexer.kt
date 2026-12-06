package app.palladium.engine.js

/** [text] is what the page sees as the error's message (V8's wording); the exception's own message adds the position for our logs. */
class SyntaxErrorEx(val text: String, val line: Int, val col: Int) : RuntimeException("$text ($line:$col)")

enum class T { IDENT, KEYWORD, PUNCT, NUM, BIGINT, STRING, TEMPLATE, REGEX, PRIVATE, EOF }

class Token(val type: T, val value: String, val start: Int, val end: Int, val line: Int, val col: Int, val nlBefore: Boolean) {
    /** `010`: a number strict mode code may not write. */
    var legacyOctal = false
    var num = 0.0
    var cooked: String? = null          // string / template cooked value (null = invalid escape in tagged template)
    var raw: String = ""                 // template raw
    var templateTail = false             // template chunk ends with ` (else ${)
    var regexFlags = ""
    var escaped = false                  // identifier contained escapes (cannot be keyword)
    override fun toString() = "$type($value)"
}

private val KEYWORDS = setOf("break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else", "export", "extends", "finally", "for", "function", "if", "import", "in", "instanceof", "new", "return", "super", "switch", "this", "throw", "try", "typeof", "var", "void", "while", "with", "null", "true", "false", "enum")

private val PUNCTS = listOf(">>>=", "...", "===", "!==", "**=", "<<=", ">>=", ">>>", "&&=", "||=", "??=",
    "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "?.", "++", "--", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>", "**",
    "{", "}", "(", ")", "[", "]", ";", ",", "<", ">", "+", "-", "*", "/", "%", "&", "|", "^", "!", "~", "?", ":", "=", ".", "@", "#")

/** [PUNCTS] by first character, longest first as in the list: most characters start none or one or two of them. */
private val PUNCT_BY_CHAR: Array<List<String>> = Array(128) { c -> PUNCTS.filter { it[0].code == c } }

/** On-demand tokenizer; the parser tells it whether a '/' starts a regex. */
class Lexer(val src: String) {
    var pos = 0
    var line = 1
    private var lineStart = 0

    fun error(msg: String): Nothing = throw SyntaxErrorEx(msg, line, pos - lineStart + 1)

    private fun isIdStart(c: Int) = c == '$'.code || c == '_'.code || (c < 128 && (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code)) || (c >= 128 && Character.isUnicodeIdentifierStart(c))
    private fun isIdPart(c: Int) = c == '$'.code || c == '_'.code || (c < 128 && (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code)) || (c >= 128 && (Character.isUnicodeIdentifierPart(c) || c == 0x200C || c == 0x200D))
    private fun isLineTerm(c: Char) = c == '\n' || c == '\r' || c == ' ' || c == ' '

    /** Skip whitespace and comments; returns true if a line terminator was crossed. */
    private fun skipTrivia(): Boolean {
        var nl = false
        while (pos < src.length) {
            val c = src[pos]
            when {
                c == '\n' || c == ' ' || c == ' ' -> { pos++; line++; lineStart = pos; nl = true }
                c == '\r' -> { pos++; if (pos < src.length && src[pos] == '\n') pos++; line++; lineStart = pos; nl = true }
                c == ' ' || c == '\t' || c == '\u000b' || c == '\u000c' || c == ' ' || c == '﻿' || (c.code > 127 && Character.isSpaceChar(c)) -> pos++
                c == '/' && pos + 1 < src.length && src[pos + 1] == '/' -> { while (pos < src.length && !isLineTerm(src[pos])) pos++ }
                c == '/' && pos + 1 < src.length && src[pos + 1] == '*' -> {
                    val e = src.indexOf("*/", pos + 2); if (e < 0) error("Invalid or unexpected token")
                    for (k in pos until e) if (isLineTerm(src[k])) { nl = true; line++; lineStart = k + 1 }
                    pos = e + 2
                }
                c == '<' && src.startsWith("<!--", pos) -> { while (pos < src.length && !isLineTerm(src[pos])) pos++ }
                c == '-' && src.startsWith("-->", pos) && (nl || pos == 0) -> { while (pos < src.length && !isLineTerm(src[pos])) pos++ }
                c == '#' && pos == 0 && src.startsWith("#!") -> { while (pos < src.length && !isLineTerm(src[pos])) pos++ }
                else -> return nl
            }
        }
        return nl
    }

    fun next(regexAllowed: Boolean): Token {
        val nl = skipTrivia()
        val start = pos
        val col = pos - lineStart + 1
        if (pos >= src.length) return Token(T.EOF, "", pos, pos, line, col, nl)
        val c = src[pos]
        val cp = src.codePointAt(pos)
        if (isIdStart(cp) || c == '\\') {
            val (name, esc) = identName()
            val tok = Token(if (!esc && name in KEYWORDS) T.KEYWORD else T.IDENT, name, start, pos, line, col, nl)
            tok.escaped = esc
            return tok
        }
        if (c == '#' && pos + 1 < src.length && (isIdStart(src.codePointAt(pos + 1)) || src[pos + 1] == '\\')) {
            pos++
            val (name, _) = identName()
            return Token(T.PRIVATE, name, start, pos, line, col, nl)
        }
        if (c in '0'..'9' || (c == '.' && pos + 1 < src.length && src[pos + 1] in '0'..'9')) return number(start, col, nl)
        if (c == '"' || c == '\'') { val s = string(c); return Token(T.STRING, s, start, pos, line, col, nl).also { it.cooked = s } }
        if (c == '`') { pos++; return template(start, col, nl) }
        if (c == '/' && regexAllowed) return regex(start, col, nl)
        val cands = if (c.code < 128) PUNCT_BY_CHAR[c.code] else PUNCTS
        for (pi in cands.indices) {
            val p = cands[pi]
            if (src.startsWith(p, pos)) {
                // `?.` followed by a digit is `?` then `.5`
                if (p == "?." && pos + 2 < src.length && src[pos + 2] in '0'..'9') continue
                pos += p.length
                return Token(T.PUNCT, p, start, pos, line, col, nl)
            }
        }
        error("Invalid or unexpected token")
    }

    private fun identName(): Pair<String, Boolean> {
        // a plain ASCII name (nearly all of them): one substring, no builder
        val s0 = pos; var p = pos
        while (p < src.length) { val c = src[p]; if ((c in 'a'..'z') || (c in 'A'..'Z') || c == '_' || c == '$' || (p > s0 && c in '0'..'9')) p++ else break }
        if (p > s0 && (p >= src.length || (src[p] != '\\' && src[p].code < 128))) { pos = p; return app.palladium.engine.page.Intern.of(src.substring(s0, p)) to false }
        val sb = StringBuilder(); var esc = false
        while (pos < src.length) {
            val c = src[pos]
            if (c == '\\') {
                if (pos + 1 >= src.length || src[pos + 1] != 'u') error("Invalid escape in identifier")
                pos += 2
                val cp = unicodeEscape()
                sb.appendCodePoint(cp); esc = true
                continue
            }
            val cp = src.codePointAt(pos)
            if (sb.isEmpty() && !isIdStart(cp)) break
            if (sb.isNotEmpty() && !isIdPart(cp)) break
            sb.appendCodePoint(cp); pos += Character.charCount(cp)
        }
        return sb.toString() to esc
    }

    private fun hexVal(c: Char): Int = when (c) { in '0'..'9' -> c - '0'; in 'a'..'f' -> c - 'a' + 10; in 'A'..'F' -> c - 'A' + 10; else -> -1 }

    /** After "\\u": parse XXXX or {X...}. */
    private fun unicodeEscape(): Int {
        if (pos < src.length && src[pos] == '{') {
            pos++; var v = 0; var n = 0
            while (pos < src.length && src[pos] != '}') { val h = hexVal(src[pos]); if (h < 0) error("Invalid Unicode escape sequence"); v = v * 16 + h; if (v > 0x10FFFF) error("Invalid code point"); pos++; n++ }
            if (n == 0 || pos >= src.length) error("Invalid Unicode escape sequence")
            pos++
            return v
        }
        if (pos + 4 > src.length) error("Invalid Unicode escape sequence")
        var v = 0
        for (k in 0 until 4) { val h = hexVal(src[pos + k]); if (h < 0) error("Invalid Unicode escape sequence"); v = v * 16 + h }
        pos += 4
        return v
    }

    private fun number(start: Int, col: Int, nl: Boolean): Token {
        val c = src[pos]
        fun digits(ok: (Char) -> Boolean): String {
            val sb = StringBuilder()
            while (pos < src.length && (ok(src[pos]) || (src[pos] == '_' && sb.isNotEmpty() && pos + 1 < src.length && ok(src[pos + 1])))) { if (src[pos] != '_') sb.append(src[pos]); pos++ }
            return sb.toString()
        }
        if (c == '0' && pos + 1 < src.length && src[pos + 1].lowercaseChar() in "xob") {
            val radix = when (src[pos + 1].lowercaseChar()) { 'x' -> 16; 'o' -> 8; else -> 2 }
            pos += 2
            val d = digits { hexVal(it) in 0 until radix }
            if (d.isEmpty()) error("Invalid or unexpected token")
            if (pos < src.length && src[pos] == 'n') { pos++; return Token(T.BIGINT, java.math.BigInteger(d, radix).toString(), start, pos, line, col, nl) }
            checkAfterNumber()
            return Token(T.NUM, src.substring(start, pos), start, pos, line, col, nl).also { it.num = java.math.BigInteger(d, radix).toDouble() }
        }
        // legacy octal 0777
        if (c == '0' && pos + 1 < src.length && src[pos + 1] in '0'..'9') {
            var k = pos + 1; var octal = true
            while (k < src.length && src[k] in '0'..'9') { if (src[k] >= '8') octal = false; k++ }
            if (octal) { val d = src.substring(pos + 1, k); pos = k; checkAfterNumber(); return Token(T.NUM, src.substring(start, pos), start, pos, line, col, nl).also { it.num = d.toLong(8).toDouble(); it.legacyOctal = true } }
        }
        val intPart = digits { it in '0'..'9' }
        if (pos < src.length && src[pos] == 'n') { pos++; return Token(T.BIGINT, java.math.BigInteger(intPart.ifEmpty { "0" }).toString(), start, pos, line, col, nl) }
        val sb = StringBuilder(intPart)
        if (pos < src.length && src[pos] == '.') { pos++; sb.append('.'); sb.append(digits { it in '0'..'9' }) }
        if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
            val save = pos
            pos++; sb.append('e')
            if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) { sb.append(src[pos]); pos++ }
            val e = digits { it in '0'..'9' }
            if (e.isEmpty()) { pos = save; error("Invalid or unexpected token") }
            sb.append(e)
        }
        checkAfterNumber()
        val s = sb.toString().let { if (it.startsWith(".")) "0$it" else it }.let { if (it.endsWith(".")) it + "0" else it }.replace(".e", ".0e")
        return Token(T.NUM, src.substring(start, pos), start, pos, line, col, nl).also { it.num = s.toDouble() }
    }
    private fun checkAfterNumber() { if (pos < src.length && (isIdStart(src.codePointAt(pos)) || src[pos] in '0'..'9')) error("Invalid or unexpected token") }

    private fun string(q: Char): String {
        pos++
        val sb = StringBuilder()
        while (true) {
            if (pos >= src.length) error("Invalid or unexpected token")
            val c = src[pos]
            if (c == q) { pos++; break }
            if (c == '\\') { pos++; escape(sb, false) ?: error("Invalid hexadecimal escape sequence"); continue }
            if (c == '\n' || c == '\r') error("Invalid or unexpected token")
            sb.append(c); pos++
        }
        return app.palladium.engine.page.Intern.of(sb.toString())
    }

    /** Parse an escape after the backslash; returns null for invalid escapes (templates). */
    private fun escape(sb: StringBuilder, template: Boolean): Unit? {
        if (pos >= src.length) error("Invalid hexadecimal escape sequence")
        val c = src[pos]; pos++
        when (c) {
            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'v' -> sb.append('\u000b')
            '0' -> { if (pos < src.length && src[pos] in '0'..'9') { if (template) return null; pos--; legacyOctal(sb) } else sb.append('\u0000') }
            in '1'..'7' -> { if (template) return null; pos--; legacyOctal(sb) }
            '8', '9' -> { if (template) return null; sb.append(c) }
            'x' -> { if (pos + 2 > src.length) return if (template) null else error("Invalid hexadecimal escape sequence"); val a = hexVal(src[pos]); val b = hexVal(src[pos + 1]); if (a < 0 || b < 0) { if (template) return null; error("Invalid hexadecimal escape sequence") }; sb.append((a * 16 + b).toChar()); pos += 2 }
            'u' -> { val save = pos; try { sb.appendCodePoint(unicodeEscape()) } catch (e: SyntaxErrorEx) { if (template) { pos = save; return null }; throw e } }
            '\r' -> { if (pos < src.length && src[pos] == '\n') pos++; line++; lineStart = pos }
            '\n', ' ', ' ' -> { line++; lineStart = pos }
            else -> sb.append(c)
        }
        return Unit
    }
    private fun legacyOctal(sb: StringBuilder) {
        var v = 0; var n = 0
        val max = if (src[pos] <= '3') 3 else 2
        while (n < max && pos < src.length && src[pos] in '0'..'7') { v = v * 8 + (src[pos] - '0'); pos++; n++ }
        sb.append(v.toChar())
    }

    /** Template chunk: after ` or } (continuation). */
    fun template(start: Int, col: Int, nl: Boolean): Token {
        val cooked = StringBuilder(); val raw = StringBuilder()
        var valid = true
        while (true) {
            if (pos >= src.length) error("Unexpected end of input")
            val c = src[pos]
            if (c == '`') { pos++; val t = Token(T.TEMPLATE, cooked.toString(), start, pos, line, col, nl); t.cooked = if (valid) cooked.toString() else null; t.raw = raw.toString(); t.templateTail = true; return t }
            if (c == '$' && pos + 1 < src.length && src[pos + 1] == '{') { pos += 2; val t = Token(T.TEMPLATE, cooked.toString(), start, pos, line, col, nl); t.cooked = if (valid) cooked.toString() else null; t.raw = raw.toString(); t.templateTail = false; return t }
            if (c == '\\') {
                val s = pos; pos++
                if (escape(cooked, true) == null) { valid = false; // skip the bad escape chars for raw
                    while (pos < src.length && src[pos] != '`' && src[pos] != '\\' && !(src[pos] == '$' && pos + 1 < src.length && src[pos + 1] == '{') && (src[pos].isLetterOrDigit() || src[pos] == '{' || src[pos] == '}')) { if (src[pos] == '}' ) { pos++; break }; pos++ } }
                raw.append(src.substring(s, pos).replace("\r\n", "\n").replace('\r', '\n'))
                continue
            }
            if (c == '\r') { pos++; if (pos < src.length && src[pos] == '\n') pos++; cooked.append('\n'); raw.append('\n'); line++; lineStart = pos; continue }
            if (c == '\n') { line++; lineStart = pos + 1 }
            cooked.append(c); raw.append(c); pos++
        }
    }

    /** Continue a template after the parser consumed the closing '}' of a substitution. */
    fun templateContinue(): Token { val col = pos - lineStart + 1; return template(pos, col, false) }

    private fun regex(start: Int, col: Int, nl: Boolean): Token {
        pos++
        var inClass = false
        val sb = StringBuilder()
        while (true) {
            if (pos >= src.length || isLineTerm(src[pos])) error("Invalid regular expression: missing /")
            val c = src[pos]
            if (c == '\\') { sb.append(c); pos++; if (pos >= src.length || isLineTerm(src[pos])) error("Invalid regular expression: missing /"); sb.append(src[pos]); pos++; continue }
            if (c == '[') inClass = true else if (c == ']') inClass = false
            else if (c == '/' && !inClass) { pos++; break }
            sb.append(c); pos++
        }
        val fs = pos
        while (pos < src.length && isIdPart(src.codePointAt(pos))) pos++
        val t = Token(T.REGEX, sb.toString(), start, pos, line, col, nl)
        t.regexFlags = src.substring(fs, pos)
        return t
    }
}
