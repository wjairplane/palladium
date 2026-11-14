package app.palladium.engine.html

import app.palladium.engine.dom.*

private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr", "basefont", "bgsound", "frame", "keygen")
private val FORMATTING = setOf("a", "b", "big", "code", "em", "font", "i", "nobr", "s", "small", "strike", "strong", "tt", "u")
private val HEAD_TAGS = setOf("base", "basefont", "bgsound", "link", "meta", "noframes", "script", "style", "template", "title")
private val SPECIAL_SCOPE = setOf("applet", "caption", "html", "table", "td", "th", "marquee", "object", "template")
private val BLOCK_CLOSES_P = setOf("address", "article", "aside", "blockquote", "center", "details", "dialog", "dir", "div", "dl", "fieldset", "figcaption", "figure", "footer", "header", "hgroup", "main", "menu", "nav", "ol", "p", "section", "summary", "ul", "h1", "h2", "h3", "h4", "h5", "h6", "pre", "listing", "form", "table", "hr", "xmp", "plaintext", "li", "dd", "dt")
private val RAW_PARENTS = setOf("title", "style", "script", "textarea", "xmp", "iframe", "noembed", "noframes", "noscript", "plaintext")
private val TABLE_SECTIONS = setOf("tbody", "thead", "tfoot")
private val SCOPE_BOUNDARY = SPECIAL_SCOPE + setOf("foreignObject", "desc", "title")

class HtmlParser(private val input: String, private val doc: Document, private val scripting: Boolean = true, private val declarativeShadow: Boolean = false) {
    private val tk = Tokenizer(input)
    private val stack = ArrayList<Element>()
    private val formatting = ArrayList<Element?>() // null = marker
    private var head: Element? = null
    private var bodyStarted = false
    private var form: Element? = null
    private var framesetOk = true
    /** Scripts encountered during parse, in document order, for the host to run. */
    val scripts = ArrayList<Element>()
    var onScriptElement: ((Element) -> Unit)? = null

    private val cur: Node get() = stack.lastOrNull() ?: doc

    fun parse(): Document {
        while (true) {
            val t = tk.next()
            if (t === Token.EOF) break
            process(t)
        }
        finish()
        return doc
    }

    private fun finish() {
        ensureHtml(); ensureHead(); ensureBody()
        moveTemplateContents()
        if (doc.children.none { it is DocumentType }) doc.quirks = true
        // flatten (stack stays; nothing else needed)
    }

    // ----- structure helpers
    private fun ensureHtml() {
        if (doc.documentElement == null) {
            val h = Element("html"); doc.appendChild(h); stack.add(h)
        } else if (stack.isEmpty()) stack.add(doc.documentElement!!)
    }
    private fun ensureHead() {
        ensureHtml()
        if (head == null) {
            head = Element("head"); doc.documentElement!!.appendChild(head!!)
            // head is "open" only until body begins; keep track via flag
        }
    }
    private fun ensureBody() {
        ensureHead()
        if (!bodyStarted) {
            bodyStarted = true
            while (stack.size > 1) stack.removeAt(stack.size - 1)
            val b = Element("body"); doc.documentElement!!.appendChild(b); stack.add(b)
        }
    }

    private fun inHeadPhase() = !bodyStarted
    /** A `<template>` is open: what is inside it is parsed like body content even before the body has started (a template in `<head>`). */
    private fun inTemplate() = stack.any { it.localName == "template" && it.namespace == Element.HTML_NS }
    private fun create(name: String, attrs: Map<String, String>, ns: String = Element.HTML_NS): Element {
        val e = Element(name, ns); e.attrs.putAll(attrs); e.document = doc
        if (name == "template" && ns == Element.HTML_NS) templates.add(e)
        return e
    }
    private val templates = ArrayList<Element>()
    /** What the parser put under each `<template>` becomes the template's contents (a fragment of its own), out of reach of the page's tree. */
    private fun moveTemplateContents() {
        for (t in templates.asReversed()) {
            val host = t.parent as? Element
            // declarative shadow DOM: `<template shadowrootmode=open|closed>` in an element that can have a shadow root and has none yet becomes it
            if (declarativeShadow && host != null && host.shadow == null && host.namespace == Element.HTML_NS && t.attrs["shadowrootmode"].let { it == "open" || it == "closed" } && canHostShadow(host)) {
                val sr = ShadowRoot(host, t.attrs["shadowrootmode"]!!, t.attrs.containsKey("shadowrootdelegatesfocus"), "named", t.attrs.containsKey("shadowrootclonable"), t.attrs.containsKey("shadowrootserializable"))
                sr.document = doc
                for (k in t.children) { k.parent = sr; sr.children.add(k) }
                t.children.clear()
                host.shadow = sr; doc.shadowCount++
                host.children.remove(t); t.parent = null
                continue
            }
            if (t.children.isEmpty()) continue
            val c = t.templateContent!!
            for (k in t.children) { k.parent = c; c.children.add(k) }
            t.children.clear()
        }
    }
    private fun canHostShadow(e: Element) = e.localName in SHADOW_HOSTS || CustomNames.isValid(e.localName)

    private fun fosterParent(): Boolean {
        val c = cur as? Element ?: return false
        return c.namespace == Element.HTML_NS && (c.localName == "table" || c.localName in TABLE_SECTIONS || c.localName == "tr")
    }

    private fun insertNode(n: Node) {
        val structural = n is Element && n.isHtml("caption", "colgroup", "col", "tbody", "thead", "tfoot", "tr", "td", "th", "template", "style", "script", "input", "form")
        if (!structural && fosterParent()) {
            val ti = stack.indexOfLast { it.isHtml("table") }
            if (ti >= 0) {
                val table = stack[ti]
                val p = table.parent
                if (p != null) { p.insertBefore(n, table); return }
                stack.getOrNull(ti - 1)?.appendChild(n); return
            }
        }
        cur.appendChild(n)
    }

    private fun insertElement(e: Element, push: Boolean = true) {
        insertNode(e)
        if (push) stack.add(e)
    }

    private fun insertText(s: String) {
        if (s.isEmpty()) return
        if (fosterParent()) {
            val ti = stack.indexOfLast { it.isHtml("table") }
            val table = stack.getOrNull(ti)
            val p = table?.parent
            if (table != null && p != null) {
                val prev = table.previousSibling
                if (prev is Text) prev.data += s else p.insertBefore(Text(s).also { it.document = doc }, table)
                return
            }
        }
        val last = cur.lastChild
        if (last is Text) last.data += s else cur.appendChild(Text(s).also { it.document = doc })
    }

    // ----- stack helpers
    private fun inScope(name: String, listItem: Boolean = false, button: Boolean = false, table: Boolean = false): Boolean {
        for (i in stack.indices.reversed()) {
            val e = stack[i]
            if (e.localName == name && e.namespace == Element.HTML_NS) return true
            if (table) { if (e.isHtml("html", "table", "template")) return false; continue }
            if (e.isHtml(*SCOPE_BOUNDARY.toTypedArray()) || e.namespace != Element.HTML_NS && e.localName in SCOPE_BOUNDARY) return false
            if (listItem && e.isHtml("ol", "ul")) return false
            if (button && e.isHtml("button")) return false
        }
        return false
    }

    private fun popUntil(name: String) {
        while (stack.isNotEmpty()) { val e = stack.removeAt(stack.size - 1); if (e.localName == name) break }
    }
    private fun popUntilAny(vararg names: String) {
        while (stack.isNotEmpty()) { val e = stack.removeAt(stack.size - 1); if (e.localName in names) break }
    }

    private fun closeP() {
        if (inScope("p", button = true)) { generateImplied("p"); popUntil("p") }
    }
    private fun generateImplied(except: String? = null) {
        while (stack.isNotEmpty()) {
            val n = stack.last().localName
            if (n != except && n in SET_TREEBUILDER_1) stack.removeAt(stack.size - 1) else break
        }
    }

    // ----- formatting elements
    private fun pushFormatting(e: Element) {
        var count = 0
        for (i in formatting.indices.reversed()) {
            val f = formatting[i] ?: break
            if (f.localName == e.localName && f.attrs == e.attrs) { count++; if (count >= 3) { formatting.removeAt(i); break } }
        }
        formatting.add(e)
    }
    private fun reconstruct() {
        if (formatting.isEmpty()) return
        val last = formatting.last()
        if (last == null || stack.contains(last)) return
        var i = formatting.size - 1
        while (i > 0) { val p = formatting[i - 1]; if (p == null || stack.contains(p)) break; i-- }
        while (i < formatting.size) {
            val old = formatting[i]!!
            val ne = create(old.localName, old.attrs)
            insertElement(ne)
            formatting[i] = ne
            i++
        }
    }
    private fun clearFormattingToMarker() {
        while (formatting.isNotEmpty()) if (formatting.removeAt(formatting.size - 1) == null) break
    }

    private fun adoptionAgency(name: String) {
        if (stack.isNotEmpty() && stack.last().localName == name && !formatting.contains(stack.last())) { stack.removeAt(stack.size - 1); return }
        repeat(8) {
            val fe = formatting.lastOrNull { it != null && it.localName == name } ?: run { anyOtherEnd(name); return }
            if (!stack.contains(fe)) { formatting.remove(fe); return }
            if (!inScope(fe.localName)) return
            val feIdx = stack.indexOf(fe)
            val furthest = (feIdx + 1 until stack.size).firstOrNull { isSpecial(stack[it]) }?.let { stack[it] }
            if (furthest == null) {
                while (stack.size > feIdx) stack.removeAt(stack.size - 1)
                formatting.remove(fe); return
            }
            val common = stack[feIdx - 1]
            var bookmark = formatting.indexOf(fe)
            var node: Element = furthest; var last: Element = furthest
            var nodeIdx = stack.indexOf(furthest)
            var inner = 0
            while (true) {
                inner++
                nodeIdx--
                node = stack[nodeIdx]
                if (node === fe) break
                if (inner > 3 && formatting.contains(node)) formatting.remove(node)
                if (!formatting.contains(node)) { stack.removeAt(nodeIdx); continue }
                val ne = create(node.localName, node.attrs)
                formatting[formatting.indexOf(node)] = ne
                stack[nodeIdx] = ne
                node = ne
                if (last === furthest) bookmark = formatting.indexOf(ne) + 1
                last.parent?.removeChild(last)
                node.appendChild(last)
                last = node
            }
            last.parent?.removeChild(last)
            if (common.isHtml("table", "tbody", "tfoot", "thead", "tr")) {
                val ti = stack.indexOfLast { it.isHtml("table") }
                stack.getOrNull(ti)?.let { t -> t.parent?.insertBefore(last, t) }
            } else common.appendChild(last)
            val ne = create(fe.localName, fe.attrs)
            furthest.children.toList().forEach { furthest.removeChild(it); ne.appendChild(it) }
            furthest.appendChild(ne)
            val fi = formatting.indexOf(fe)
            formatting.remove(fe)
            if (fi in 0 until bookmark) bookmark--
            formatting.add(minOf(bookmark, formatting.size), ne)
            stack.remove(fe)
            stack.add(stack.indexOf(furthest) + 1, ne)
        }
    }
    private fun isSpecial(e: Element) = e.namespace != Element.HTML_NS || e.localName in SPECIAL_ELEMENTS
    private fun anyOtherEnd(name: String) {
        for (i in stack.indices.reversed()) {
            val n = stack[i]
            if (n.localName == name) { generateImplied(name); while (stack.size > i) stack.removeAt(stack.size - 1); return }
            if (isSpecial(n)) return
        }
    }

    // ----- dispatch
    private fun process(t: Token) {
        if (t !is Token.Chars) skipNewline = false
        when (t) {
            is Token.Doctype -> {
                if (doc.children.none { it is DocumentType }) {
                    doc.appendChild(DocumentType(t.name))
                    doc.quirks = t.name != "html"
                }
            }
            is Token.Comment -> {
                if (stack.isEmpty()) doc.appendChild(Comment(t.data).also { it.document = doc })
                else insertNode(Comment(t.data).also { it.document = doc })
            }
            is Token.Chars -> chars(t.data)
            is Token.StartTag -> start(t)
            is Token.EndTag -> end(t.name)
            Token.EOF -> {}
        }
    }

    private fun chars(d0: String) {
        var data = d0
        if (skipNewline) { skipNewline = false; if (data.startsWith("\n")) data = data.substring(1) }
        if (data.isEmpty()) return
        val top = stack.lastOrNull()
        if (top != null && top.namespace == Element.HTML_NS && top.localName in RAW_PARENTS) { insertText(data); return }
        if (!bodyStarted && !inTemplate()) {
            val ws = data.takeWhile { it == ' ' || it == '\n' || it == '\t' || it == '\u000c' }
            val rest = data.substring(ws.length)
            if (stack.isNotEmpty() && ws.isNotEmpty() && head != null && stack.last().localName == "head") insertText(ws)
            if (rest.isEmpty()) return
            ensureBody()
            reconstruct(); insertText(rest); framesetOk = false
            return
        }
        // inside a select, only text allowed
        reconstruct()
        if (data.any { !it.isWhitespace() }) framesetOk = false
        insertText(data)
    }

    private fun start(t: Token.StartTag) {
        val n = t.name
        val a = t.attrs
        // foreign content
        val c = stack.lastOrNull()
        if (c != null && c.namespace != Element.HTML_NS && n !in SET_TREEBUILDER_2) {
            val e = create(if (c.namespace == Element.SVG_NS) svgCase(n) else n, a, c.namespace)
            insertElement(e, push = !t.selfClosing); return
        }
        if (n == "svg" || n == "math") {
            ensureBody(); reconstruct()
            val e = create(n, a, if (n == "svg") Element.SVG_NS else "http://www.w3.org/1998/Math/MathML")
            insertElement(e, push = !t.selfClosing); return
        }
        if (n == "html") {
            ensureHtml()
            val r = doc.documentElement!!
            for ((k, v) in a) if (k !in r.attrs) r.attrs[k] = v
            r.attrsReplaced()
            return
        }
        if (!bodyStarted && !inTemplate()) {
            when {
                n == "head" -> { ensureHtml(); if (head == null) { head = create("head", a); doc.documentElement!!.appendChild(head!!); stack.add(head!!) } ; return }
                n in HEAD_TAGS || (n == "noscript" && !scripting) -> {
                    ensureHtml(); ensureHead()
                    if (stack.last() !== head) { while (stack.size > 1) stack.removeAt(stack.size - 1); stack.add(head!!) }
                    headTag(t); return
                }
                n == "body" -> {
                    ensureHead(); bodyStarted = true
                    while (stack.size > 1) stack.removeAt(stack.size - 1)
                    val b = create("body", a); doc.documentElement!!.appendChild(b); stack.add(b); return
                }
                n == "frameset" -> {
                    ensureHead(); bodyStarted = true
                    while (stack.size > 1) stack.removeAt(stack.size - 1)
                    val b = create("frameset", a); doc.documentElement!!.appendChild(b); stack.add(b); return
                }
                else -> ensureBody()
            }
        }
        if (n in HEAD_TAGS) { headTag(t); return }
        bodyTag(t)
    }

    private fun svgCase(n: String): String = SVG_CASE[n] ?: n

    private fun headTag(t: Token.StartTag) {
        val n = t.name
        val e = create(n, t.attrs)
        insertElement(e, push = n !in VOID)
        when (n) {
            "title" -> { tk.rawTextEnd = "title"; tk.rawIsRcdata = true }
            "style", "noframes" -> { tk.rawTextEnd = n; tk.rawIsRcdata = false }
            "noscript" -> { if (scripting) { tk.rawTextEnd = n; tk.rawIsRcdata = false } }
            "script" -> { tk.rawTextEnd = "script"; tk.rawIsRcdata = false }
        }
        if (n == "script") {
            // body accumulates until end tag; handled in end()
        }
    }

    private fun bodyTag(t: Token.StartTag) {
        val n = t.name; val a = t.attrs
        when (n) {
            "body" -> { val b = doc.body; if (b != null) { for ((k, v) in a) if (k !in b.attrs) b.attrs[k] = v; b.attrsReplaced() }; return }
            "address", "article", "aside", "blockquote", "center", "details", "dialog", "dir", "div", "dl", "fieldset", "figcaption", "figure", "footer", "header", "hgroup", "main", "menu", "nav", "ol", "p", "section", "summary", "ul" -> {
                closeP(); insertElement(create(n, a))
            }
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                closeP()
                if (stack.last().isHtml("h1", "h2", "h3", "h4", "h5", "h6")) stack.removeAt(stack.size - 1)
                insertElement(create(n, a))
            }
            "pre", "listing" -> { closeP(); insertElement(create(n, a)); skipNewline = true }
            "form" -> {
                if (form != null) return
                closeP(); val f = create(n, a); form = f; insertElement(f)
            }
            "li" -> {
                for (i in stack.indices.reversed()) {
                    val e = stack[i]
                    if (e.isHtml("li")) { generateImplied("li"); popUntil("li"); break }
                    if (isSpecial(e) && !e.isHtml("address", "div", "p")) break
                }
                closeP(); insertElement(create(n, a))
            }
            "dd", "dt" -> {
                for (i in stack.indices.reversed()) {
                    val e = stack[i]
                    if (e.isHtml("dd", "dt")) { generateImplied(e.localName); popUntil(e.localName); break }
                    if (isSpecial(e) && !e.isHtml("address", "div", "p")) break
                }
                closeP(); insertElement(create(n, a))
            }
            "plaintext" -> { closeP(); insertElement(create(n, a)); tk.rawTextEnd = "\u0000plaintext"; }
            "button" -> {
                if (inScope("button")) { generateImplied(); popUntil("button") }
                reconstruct(); insertElement(create(n, a)); framesetOk = false
            }
            "a" -> {
                formatting.lastOrNull { it != null && it.localName == "a" }?.let { adoptionAgency("a"); formatting.remove(it); stack.remove(it) }
                reconstruct(); val e = create(n, a); insertElement(e); pushFormatting(e)
            }
            in FORMATTING -> {
                if (n == "nobr" && inScope("nobr")) { adoptionAgency("nobr"); reconstruct() }
                reconstruct(); val e = create(n, a); insertElement(e); pushFormatting(e)
            }
            "applet", "marquee", "object" -> { reconstruct(); insertElement(create(n, a)); formatting.add(null); framesetOk = false }
            "table" -> {
                if (!doc.quirks) closeP()
                insertElement(create(n, a)); framesetOk = false
            }
            "area", "br", "embed", "img", "keygen", "wbr", "input" -> {
                reconstruct(); insertElement(create(n, a), push = false); framesetOk = false
            }
            "param", "source", "track" -> insertElement(create(n, a), push = false)
            "hr" -> { closeP(); insertElement(create(n, a), push = false); framesetOk = false }
            "image" -> start(Token.StartTag("img", a, t.selfClosing))
            "textarea" -> { insertElement(create(n, a)); tk.rawTextEnd = "textarea"; tk.rawIsRcdata = true; skipNewline = true }
            "xmp" -> { closeP(); reconstruct(); insertElement(create(n, a)); tk.rawTextEnd = "xmp"; tk.rawIsRcdata = false }
            "iframe", "noembed" -> { insertElement(create(n, a)); tk.rawTextEnd = n; tk.rawIsRcdata = false }
            "noscript" -> { insertElement(create(n, a)); if (scripting) { tk.rawTextEnd = n; tk.rawIsRcdata = false } }
            "select" -> { reconstruct(); insertElement(create(n, a)); framesetOk = false }
            "optgroup", "option" -> {
                if (stack.last().isHtml("option")) stack.removeAt(stack.size - 1)
                reconstruct(); insertElement(create(n, a))
            }
            "rb", "rtc" -> { if (inScope("ruby")) generateImplied(); insertElement(create(n, a)) }
            "rp", "rt" -> { if (inScope("ruby")) generateImplied("rtc"); insertElement(create(n, a)) }
            "caption", "col", "colgroup", "tbody", "td", "tfoot", "th", "thead", "tr" -> tableTag(t)
            "frame", "head" -> {}
            "frameset" -> insertElement(create(n, a))
            "template" -> { insertElement(create(n, a)) }
            else -> { reconstruct(); insertElement(create(n, a), push = n !in VOID) }
        }
    }
    private var skipNewline = false

    private fun clearToTableContext() {
        while (stack.size > 1 && !stack.last().isHtml("table", "template", "html")) stack.removeAt(stack.size - 1)
    }
    private fun clearToBodyContext() {
        while (stack.size > 1 && !stack.last().isHtml("tbody", "tfoot", "thead", "template", "html")) stack.removeAt(stack.size - 1)
    }
    private fun clearToRowContext() {
        while (stack.size > 1 && !stack.last().isHtml("tr", "template", "html")) stack.removeAt(stack.size - 1)
    }

    private fun tableTag(t: Token.StartTag) {
        val n = t.name; val a = t.attrs
        // inside a template's own content (no table between): rows and cells are plain elements, as in the spec's "in template" modes
        if (stack.indexOfLast { it.isHtml("template") } > stack.indexOfLast { it.isHtml("table") }) { insertElement(create(n, a), push = n != "col"); return }
        val inTable = stack.any { it.isHtml("table") }
        if (!inTable) { if (n in SET_TREEBUILDER_3) return }
        when (n) {
            "caption" -> { clearToTableContext(); formatting.add(null); insertElement(create(n, a)) }
            "colgroup" -> { clearToTableContext(); insertElement(create(n, a)) }
            "col" -> {
                if (!stack.last().isHtml("colgroup")) { clearToTableContext(); insertElement(create("colgroup", emptyMap())) }
                insertElement(create(n, a), push = false)
            }
            "tbody", "tfoot", "thead" -> { closeCellCaption(); clearToTableContext(); insertElement(create(n, a)) }
            "tr" -> {
                closeCellCaption()
                if (!stack.last().isHtml("tbody", "tfoot", "thead")) { clearToTableContext(); insertElement(create("tbody", emptyMap())) }
                clearToBodyContext(); insertElement(create(n, a))
            }
            "td", "th" -> {
                if (stack.last().isHtml("td", "th")) closeCellCaption()
                if (!stack.last().isHtml("tr")) {
                    closeCellCaption()
                    if (!stack.last().isHtml("tbody", "tfoot", "thead")) { clearToTableContext(); insertElement(create("tbody", emptyMap())) }
                    clearToBodyContext(); insertElement(create("tr", emptyMap()))
                }
                clearToRowContext(); insertElement(create(n, a)); formatting.add(null)
            }
        }
    }
    private fun closeCellCaption() {
        // pop open td/th/caption (and tr when switching rows)
        for (i in stack.indices.reversed()) {
            val e = stack[i]
            if (e.isHtml("table")) return
            if (e.isHtml("td", "th", "caption")) { while (stack.size > i) stack.removeAt(stack.size - 1); clearFormattingToMarker(); return }
        }
    }

    private fun end(n: String) {
        val c = stack.lastOrNull()
        if (c != null && c.namespace != Element.HTML_NS && n != "br" && n != "p") {
            for (i in stack.indices.reversed()) {
                if (stack[i].localName.equals(n, true)) { while (stack.size > i) stack.removeAt(stack.size - 1); return }
                if (stack[i].namespace == Element.HTML_NS) break
            }
            return
        }
        if (!bodyStarted && !inTemplate()) {
            when (n) {
                "head" -> { if (head != null) { while (stack.isNotEmpty() && stack.last() !== head) stack.removeAt(stack.size - 1); if (stack.isNotEmpty()) stack.removeAt(stack.size - 1); bodyStartPending = true }; return }
                "html", "body", "br" -> { ensureBody(); if (n == "br") start(Token.StartTag("br", LinkedHashMap(), false)); return }
                else -> {
                    if (stack.isNotEmpty() && stack.last().localName == n) { finishHeadElement(stack.removeAt(stack.size - 1)); return }
                    return
                }
            }
        }
        when (n) {
            "body", "html" -> return
            "br" -> { start(Token.StartTag("br", LinkedHashMap(), false)); return }
            "p" -> { if (!inScope("p", button = true)) insertElement(create("p", emptyMap()), push = false) else { generateImplied("p"); popUntil("p") } }
            "li" -> if (inScope("li", listItem = true)) { generateImplied("li"); popUntil("li") }
            "dd", "dt" -> if (inScope(n)) { generateImplied(n); popUntil(n) }
            "h1", "h2", "h3", "h4", "h5", "h6" -> if (listOf("h1", "h2", "h3", "h4", "h5", "h6").any { inScope(it) }) { generateImplied(); popUntilAny("h1", "h2", "h3", "h4", "h5", "h6") }
            "address", "article", "aside", "blockquote", "button", "center", "details", "dialog", "dir", "div", "dl", "fieldset", "figcaption", "figure", "footer", "header", "hgroup", "listing", "main", "menu", "nav", "ol", "pre", "section", "summary", "ul" ->
                if (inScope(n)) { generateImplied(); popUntil(n) }
            "form" -> { val f = form; form = null; if (f != null && stack.contains(f)) { generateImplied(); stack.remove(f) } }
            in FORMATTING -> adoptionAgency(n)
            "applet", "marquee", "object" -> if (inScope(n)) { generateImplied(); popUntil(n); clearFormattingToMarker() }
            "td", "th" -> if (inScope(n, table = true)) { generateImplied(); popUntil(n); clearFormattingToMarker() }
            "tr" -> if (inScope("tr", table = true)) { clearToRowContext(); stack.removeAt(stack.size - 1) }
            "tbody", "thead", "tfoot" -> if (inScope(n, table = true)) { clearToBodyContext(); stack.removeAt(stack.size - 1) }
            "caption" -> if (inScope("caption", table = true)) { generateImplied(); popUntil("caption"); clearFormattingToMarker() }
            "colgroup" -> if (stack.last().isHtml("colgroup")) stack.removeAt(stack.size - 1)
            "table" -> if (inScope("table", table = true)) { popUntil("table") }
            "select" -> popUntil("select")
            "option", "optgroup" -> if (stack.last().isHtml(n)) stack.removeAt(stack.size - 1)
            "script" -> { val e = stack.lastOrNull(); if (e != null && e.isHtml("script")) { stack.removeAt(stack.size - 1); finishHeadElement(e) } }
            "template" -> popUntil("template")
            else -> anyOtherEnd(n)
        }
    }
    private var bodyStartPending = false

    private fun finishHeadElement(e: Element) {
        if (e.localName == "script" && stack.none { it.localName == "template" }) { scripts.add(e); onScriptElement?.invoke(e) }
    }

    init {
        // Text for raw content (script/style/title/textarea) is delivered as Chars tokens, appended to the current element.
    }
}

private val SPECIAL_ELEMENTS = setOf("address", "applet", "area", "article", "aside", "base", "basefont", "bgsound", "blockquote", "body", "br", "button", "caption", "center", "col", "colgroup", "dd", "details", "dir", "div", "dl", "dt", "embed", "fieldset", "figcaption", "figure", "footer", "form", "frame", "frameset", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hgroup", "hr", "html", "iframe", "img", "input", "keygen", "li", "link", "listing", "main", "marquee", "menu", "meta", "nav", "noembed", "noframes", "noscript", "object", "ol", "p", "param", "plaintext", "pre", "script", "search", "section", "select", "source", "style", "summary", "table", "tbody", "td", "template", "textarea", "tfoot", "th", "thead", "title", "tr", "track", "ul", "wbr", "xmp")
private val SVG_CASE = listOf("altGlyph", "animateMotion", "animateTransform", "clipPath", "feBlend", "feColorMatrix", "feComposite", "feFlood", "feGaussianBlur", "feMerge", "feMergeNode", "feOffset", "foreignObject", "linearGradient", "radialGradient", "textPath").associateBy { it.lowercase() }

private val SHADOW_HOSTS = setOf("article", "aside", "blockquote", "body", "div", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "main", "nav", "p", "section", "span")

object Html {
    /** A document: declarative shadow DOM (`<template shadowrootmode>`) is applied; fragments ([fragment], `innerHTML`) never do that. */
    fun parse(src: String, url: String = "about:blank", scripting: Boolean = true): Document {
        val d = Document(); d.url = url
        return HtmlParser(src, d, scripting, declarativeShadow = true).parse()
    }
    fun parseWithScripts(src: String, url: String, scripting: Boolean = true): Pair<Document, HtmlParser> {
        val d = Document(); d.url = url
        val p = HtmlParser(src, d, scripting, declarativeShadow = true); p.parse(); return d to p
    }
    private fun parseForFragment(src: String): Document { val d = Document(); return HtmlParser(src, d, true).parse() }
    /** The text of [src] as the content of a `<textarea>` or `<title>` (RCDATA: character references are decoded, tags are not). */
    fun rcdataText(src: String, tag: String): String {
        val tmp = parseForFragment("<!doctype html><html><body><$tag>$src")
        return tmp.body?.descendants()?.firstOrNull { it.isHtml(tag) }?.textContent ?: ""
    }
    /**
     * Markup for the inside of a `<template>` (or a table part: `tr.innerHTML = "<td>..."`): parsed in the template's context, where rows, cells and
     * the like stay plain elements instead of being dropped as they are in a body. Scripts are left not started (a template's are never run in place).
     */
    fun templateFragment(src: String): List<Node> {
        val tmp = parseForFragment("<!doctype html><html><body><template>" + src)
        val t = tmp.body?.descendants()?.firstOrNull { it.isHtml("template") } ?: return emptyList()
        val c = t.templateContent!!
        return c.children.toList().onEach { c.removeChild(it) }
    }
    /** Parse markup into detached nodes; its `<script>`s are marked already started, so inserting them never runs them (as with innerHTML). */
    fun fragment(src: String): List<Node> {
        val tmp = parseForFragment("<!doctype html><html><body>" + src)
        return tmp.body?.children?.toList()?.onEach { n -> n.parent?.removeChild(n); if (n is Element) (sequenceOf(n) + n.descendants()).forEach { if (it.isHtml("script")) it.scriptStarted = true } } ?: emptyList()
    }
}

// sets the hot paths test against, built once
private val SET_TREEBUILDER_1 = setOf("dd", "dt", "li", "optgroup", "option", "p", "rb", "rp", "rt", "rtc")
private val SET_TREEBUILDER_2 = setOf("b", "big", "blockquote", "body", "br", "center", "code", "dd", "div", "dl", "dt", "em", "embed", "h1", "h2", "h3", "h4", "h5", "h6", "head", "hr", "i", "img", "li", "listing", "menu", "meta", "nobr", "ol", "p", "pre", "ruby", "s", "small", "span", "strong", "strike", "sub", "sup", "table", "tt", "u", "ul", "var")
private val SET_TREEBUILDER_3 = setOf("td", "th", "tr", "tbody", "thead", "tfoot", "caption", "col", "colgroup")
