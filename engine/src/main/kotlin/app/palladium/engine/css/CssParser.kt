package app.palladium.engine.css

class Declaration(val prop: String, val value: String, val important: Boolean)

sealed class Rule
class StyleRule(val selectors: List<Selector>, val decls: List<Declaration>, val order: Int) : Rule()
class MediaRule(val query: String, val rules: List<Rule>) : Rule()
class SupportsRule(val cond: String, val rules: List<Rule>) : Rule()
class LayerRule(val name: String, val rules: List<Rule>) : Rule()
class FontFaceRule(val decls: List<Declaration>) : Rule()
class KeyframesRule(val name: String, val frames: List<Pair<List<Double>, List<Declaration>>>) : Rule()
class ImportRule(val url: String, val media: String) : Rule()

class Stylesheet(val rules: List<Rule>)

object CssParser {
    private var counter = 0

    fun parse(src: String): Stylesheet {
        val p = P(stripComments(src))
        return Stylesheet(p.rules(topLevel = true))
    }

    fun parseDeclarations(src: String): List<Declaration> = P(stripComments(src)).declarations(null)

    fun parseSelectorList(src: String): List<Selector> = SelectorParser(src).parseList()

    private fun stripComments(s: String): String {
        if (!s.contains("/*")) return s
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            if (s.startsWith("/*", i)) { val e = s.indexOf("*/", i + 2); i = if (e < 0) s.length else e + 2; sb.append(' ') }
            else if (s[i] == '"' || s[i] == '\'') { val q = s[i]; sb.append(s[i++]); while (i < s.length && s[i] != q) { if (s[i] == '\\' && i + 1 < s.length) sb.append(s[i++]); sb.append(s[i++]) }; if (i < s.length) sb.append(s[i++]) }
            else sb.append(s[i++])
        }
        return sb.toString()
    }

    private class P(val s: String) {
        var i = 0
        fun eof() = i >= s.length
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        /** Read until a top-level occurrence of any stop char, honoring quotes/parens/brackets. */
        fun until(vararg stop: Char): String {
            val st = i; var depth = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\') { i += 2; continue }
                if (c == '"' || c == '\'') { i = skipString(i); continue }
                if (c == '(' || c == '[') depth++
                else if (c == ')' || c == ']') depth--
                else if (depth <= 0 && c in stop) break
                else if (c == '{' && depth <= 0 && '{' !in stop) { /* nested block inside prelude */ }
                i++
            }
            return s.substring(st, minOf(i, s.length))
        }
        fun skipString(from: Int): Int {
            val q = s[from]; var j = from + 1
            while (j < s.length && s[j] != q) { if (s[j] == '\\') j++; j++ }
            return minOf(j + 1, s.length)
        }
        fun skipBlock() {
            // at '{'
            var depth = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '"' || c == '\'') { i = skipString(i); continue }
                if (c == '\\') { i += 2; continue }
                if (c == '{') depth++
                else if (c == '}') { depth--; if (depth == 0) { i++; return } }
                i++
            }
        }
        fun block(): String { // at '{', returns inner text
            val st = i + 1; skipBlock(); return s.substring(st, maxOf(st, i - 1).coerceAtMost(s.length))
        }

        fun rules(topLevel: Boolean): List<Rule> {
            val out = ArrayList<Rule>()
            while (true) {
                ws()
                if (eof()) break
                if (s.startsWith("<!--", i)) { i += 4; continue }
                if (s.startsWith("-->", i)) { i += 3; continue }
                if (s[i] == '}') { i++; continue }
                if (s[i] == '@') atRule(out) else styleRule(out)
            }
            return out
        }

        fun atRule(out: MutableList<Rule>) {
            val st = i; i++
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '-')) i++
            val name = s.substring(st + 1, i).lowercase()
            val prelude = until('{', ';').trim()
            if (i >= s.length) return
            if (s[i] == ';') { i++; if (name == "import") parseImport(prelude)?.let(out::add); return }
            val inner = block()
            when (name) {
                "media" -> out.add(MediaRule(prelude, P(inner).rules(false)))
                "supports" -> out.add(SupportsRule(prelude, P(inner).rules(false)))
                "layer" -> out.add(LayerRule(prelude, P(inner).rules(false)))
                "container", "scope", "document", "-moz-document" -> out.addAll(P(inner).rules(false))
                "font-face" -> out.add(FontFaceRule(P(inner).declarations(null)))
                "keyframes", "-webkit-keyframes" -> out.add(KeyframesRule(prelude.trim('"', '\''), keyframes(inner)))
                else -> {}
            }
        }
        fun keyframes(inner: String): List<Pair<List<Double>, List<Declaration>>> {
            val p = P(inner); val out = ArrayList<Pair<List<Double>, List<Declaration>>>()
            while (true) {
                p.ws(); if (p.eof()) break
                val sel = p.until('{').trim(); if (p.eof()) break
                val body = p.block()
                val offs = sel.split(',').mapNotNull { when (val t = it.trim().lowercase()) { "from" -> 0.0; "to" -> 1.0; else -> t.removeSuffix("%").toDoubleFast()?.div(100) } }
                out.add(offs to P(body).declarations(null))
            }
            return out
        }
        fun parseImport(prelude: String): ImportRule? {
            var t = prelude.trim()
            val url: String
            if (t.startsWith("url(", true)) { val e = t.indexOf(')'); if (e < 0) return null; url = t.substring(4, e).trim().trim('"', '\''); t = t.substring(e + 1).trim() }
            else if (t.startsWith("\"") || t.startsWith("'")) { val q = t[0]; val e = t.indexOf(q, 1); if (e < 0) return null; url = t.substring(1, e); t = t.substring(e + 1).trim() }
            else return null
            return ImportRule(url, t)
        }

        fun styleRule(out: MutableList<Rule>) {
            val prelude = until('{').trim()
            if (eof()) return
            val body = block()
            val sels = try { SelectorParser(prelude).parseList() } catch (e: Exception) { emptyList() }
            if (sels.isEmpty()) return
            val decls = P(body).declarations(out)
            out.add(StyleRule(sels, decls, counter++))
        }

        /** Parse declarations; nested rules (CSS nesting) are appended to [nested] flattened when simple. */
        fun declarations(nested: MutableList<Rule>?): List<Declaration> {
            val out = ArrayList<Declaration>()
            while (true) {
                ws(); if (eof()) break
                if (s[i] == ';') { i++; continue }
                if (s[i] == '@') { until('{', ';'); if (!eof() && s[i] == '{') skipBlock() else i++; continue }
                val st = i
                val head = until(':', ';', '{', '}')
                if (eof()) break
                val c = s[i]
                if (c == '{') { skipBlock(); continue } // nested rule: unsupported, skip
                if (c == '}') { i++; continue }
                if (c == ';') { i++; continue }
                i++ // ':'
                var value = until(';', '}').trim()
                if (!eof() && s[i] == ';') i++
                var important = false
                val bang = Scan.importantAt(value)
                if (bang >= 0) { important = true; value = value.substring(0, bang).trim() }
                val prop = head.trim()
                if (prop.isEmpty()) continue
                out.add(Declaration(app.palladium.engine.page.Intern.of(if (prop.startsWith("--")) prop else prop.lowercase()), app.palladium.engine.page.Intern.of(value), important))
            }
            return out
        }
    }
}

class SelectorParser(private val s: String) {
    private var i = 0
    fun parseList(): List<Selector> {
        val out = ArrayList<Selector>()
        while (true) {
            ws(); if (i >= s.length) break
            out.add(parseOne())
            ws()
            if (i < s.length && s[i] == ',') i++ else break
        }
        if (i < s.length && s[i] != ',') throw IllegalArgumentException("trailing: ${s.substring(i)}")
        return out
    }
    private fun ws(): Boolean { val st = i; while (i < s.length && s[i].isWhitespace()) i++; return i > st }

    private fun parseOne(): Selector {
        val compounds = ArrayList<Compound>()
        var comb = Comb.NONE
        while (true) {
            val hadWs = ws()
            if (i >= s.length || s[i] == ',' || s[i] == ')') break
            var thisComb = comb
            when (s[i]) {
                '>' -> { thisComb = Comb.CHILD; i++; ws() }
                '+' -> { thisComb = Comb.NEXT; i++; ws() }
                '~' -> { thisComb = Comb.SUBSEQUENT; i++; ws() }
                else -> if (compounds.isNotEmpty() && hadWs) thisComb = Comb.DESCENDANT
            }
            if (compounds.isEmpty()) thisComb = Comb.NONE
            val parts = compound()
            if (parts.isEmpty()) throw IllegalArgumentException("empty compound at $i in '$s'")
            val special = parts.lastOrNull()?.let { it as? Simple.Pseudo }?.takeIf { it.name == "-slotted" || it.name == "-part" }
            if (special != null) {
                // `slot::slotted(.x)` and `host::part(name)`: what stands before is the slot (or the host), the pseudo-element's argument the subject
                val before = parts.subList(0, parts.size - 1).ifEmpty { listOf(Simple.Universal) }
                compounds.add(Compound(before, thisComb))
                compounds.add(Compound(listOf(special), if (special.name == "-slotted") Comb.SLOT else Comb.PART))
                comb = Comb.NONE
                continue
            }
            compounds.add(Compound(parts, thisComb))
            comb = Comb.NONE
        }
        if (compounds.isEmpty()) throw IllegalArgumentException("empty selector")
        return Selector(compounds)
    }

    private fun ident(): String {
        val sb = StringBuilder()
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); i += 2 }
            else if (c.isLetterOrDigit() || c == '-' || c == '_' || c.code > 127) { sb.append(c); i++ }
            else break
        }
        return sb.toString()
    }

    private fun compound(): List<Simple> {
        val parts = ArrayList<Simple>()
        while (i < s.length) {
            val c = s[i]
            when {
                c == '*' -> { i++; if (i < s.length && s[i] == '|') { i++; if (s.getOrNull(i) == '*') i++ else ident() }; parts.add(Simple.Universal) }
                c == '#' -> { i++; parts.add(Simple.Id(ident())) }
                c == '.' -> { i++; parts.add(Simple.Class(ident())) }
                c == '[' -> parts.add(attr())
                c == ':' -> parts.add(pseudo())
                c == '&' -> { i++; parts.add(Simple.Pseudo("root", null)) }
                c.isLetter() || c == '_' || c == '-' || c == '\\' || c.code > 127 -> parts.add(Simple.Type(ident()))
                else -> break
            }
        }
        return parts
    }

    private fun attr(): Simple {
        i++; ws()
        val name = ident().lowercase(); ws()
        if (i < s.length && s[i] == ']') { i++; return Simple.Attr(name, null, "", false) }
        var op = ""
        while (i < s.length && s[i] in "~|^$*=") op += s[i++]
        ws()
        val v: String
        if (s[i] == '"' || s[i] == '\'') {
            val q = s[i++]; val st = i
            while (i < s.length && s[i] != q) { if (s[i] == '\\') i++; i++ }
            v = s.substring(st, i); i++
        } else v = ident()
        ws()
        var ci = false
        if (i < s.length && (s[i] == 'i' || s[i] == 'I')) { ci = true; i++; ws() } else if (i < s.length && (s[i] == 's' || s[i] == 'S')) { i++; ws() }
        if (i < s.length && s[i] == ']') i++ else throw IllegalArgumentException("unterminated attr")
        return Simple.Attr(name, op, v, ci)
    }

    private fun pseudo(): Simple {
        i++
        val dbl = i < s.length && s[i] == ':'
        if (dbl) i++
        val name = ident().lowercase()
        if (dbl && (name == "slotted" || name == "part") && i < s.length && s[i] == '(') {
            i++
            val st = i
            var depth = 1
            while (i < s.length && depth > 0) { when (s[i]) { '(' -> depth++; ')' -> depth-- }; i++ }
            val arg = s.substring(st, i - 1)
            // ::slotted(compound) takes a selector, ::part(a b) a list of part names
            return if (name == "slotted") Simple.Pseudo("-slotted", arg, SelectorParser(arg).parseList()) else Simple.Pseudo("-part", arg.trim())
        }
        if (dbl || name in setOf("before", "after", "first-line", "first-letter")) return Simple.PseudoElement(name)
        if (i < s.length && s[i] == '(') {
            i++
            val st = i
            var depth = 1
            while (i < s.length && depth > 0) { when (s[i]) { '(' -> depth++; ')' -> depth-- }; i++ }
            val arg = s.substring(st, i - 1)
            return when (name) {
                "not", "is", "where", "matches", "has", "-webkit-any", "-moz-any", "host", "host-context" -> Simple.Pseudo(name, arg, SelectorParser(arg).parseList())
                "nth-child", "nth-last-child", "nth-of-type", "nth-last-of-type" -> {
                    val (a, b) = parseNth(arg.substringBefore(" of ").trim())
                    Simple.Pseudo(name, arg, null, a, b)
                }
                else -> Simple.Pseudo(name, arg)
            }
        }
        return Simple.Pseudo(name, null)
    }

    private fun parseNth(t0: String): Pair<Int, Int> {
        val t = t0.lowercase().replace(" ", "")
        return when {
            t == "odd" -> 2 to 1
            t == "even" -> 2 to 0
            !t.contains('n') -> 0 to (t.toIntOrNull() ?: 0)
            else -> {
                val a = t.substringBefore('n').let { if (it == "" || it == "+") 1 else if (it == "-") -1 else it.toInt() }
                val b = t.substringAfter('n').let { if (it.isEmpty()) 0 else it.toInt() }
                a to b
            }
        }
    }
}
