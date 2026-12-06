package app.palladium.engine.js.dom

import app.palladium.engine.css.CssParser
import app.palladium.engine.css.Declaration
import app.palladium.engine.dom.DocumentFragment
import app.palladium.engine.dom.Element
import app.palladium.engine.js.*

internal fun kebab(k: String): String = when {
    k == "cssFloat" -> "float"
    k.startsWith("webkit") || k.startsWith("Webkit") -> "-webkit-" + kebab(k.substring(6).replaceFirstChar { it.lowercase() })
    k.startsWith("Moz") || k.startsWith("moz") -> "-moz-" + kebab(k.substring(3).replaceFirstChar { it.lowercase() })
    else -> app.palladium.engine.css.Scan.kebab(k)
}

/** element.style: a live view over the inline `style` attribute. */
class StyleObj(proto: JSObject?, val el: Element) : JSObject(proto) {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    override val className get() = "CSSStyleDeclaration"
    fun decls(): List<Declaration> = CssParser.parseDeclarations(el.getAttribute("style") ?: "")
    private fun write(l: List<Declaration>) { el.setAttribute("style", l.joinToString(" ") { "${it.prop}: ${it.value}${if (it.important) " !important" else ""};" }) }
    fun getProp(n: String): String = decls().lastOrNull { it.prop == n }?.value ?: ""
    fun priority(n: String): String = if (decls().lastOrNull { it.prop == n }?.important == true) "important" else ""
    fun setProp(n: String, v: String, important: Boolean = false) {
        val l = decls().filter { it.prop != n }.toMutableList()
        if (v.isNotBlank()) l.add(Declaration(n, v.trim(), important))
        write(l)
    }
    fun setCss(css: String) = el.setAttribute("style", css)
    private fun member(key: Any) = key !is String || ownProp(key) != null || proto?.hasProperty(key) == true || key.toIntOrNull() != null
    override fun get(key: Any, receiver: Any?): Any? = if (!member(key)) getProp(kebab(key as String)) else super.get(key, receiver)
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean =
        if (!member(key)) { setProp(kebab(key as String), if (JS.isNullish(value)) "" else JS.toStringSafe(value)); true } else super.set(key, value, receiver)
}

private class DatasetObj(proto: JSObject?, val el: Element) : JSObject(proto) {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    override val className get() = "DOMStringMap"
    private fun attr(k: String) = "data-" + kebab(k)
    override fun getOwnProperty(key: Any): Prop? = if (key is String) el.getAttribute(attr(key))?.let { Prop(it, PWEC) } else super.getOwnProperty(key)
    override fun get(key: Any, receiver: Any?): Any? = if (key is String) el.getAttribute(attr(key)) ?: super.get(key, receiver) else super.get(key, receiver)
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean { if (key is String) { el.setAttribute(attr(key), JS.toStringSafe(value)); return true }; return super.set(key, value, receiver) }
    override fun delete(key: Any): Boolean { if (key is String) { el.removeAttribute(attr(key)); return true }; return super.delete(key) }
    override fun hasProperty(key: Any): Boolean = (key is String && el.hasAttribute(attr(key))) || super.hasProperty(key)
    override fun ownKeys(): List<Any> = el.attrs.keys.filter { it.startsWith("data-") }.map { k -> k.substring(5).replace(DATA_DASH) { it.groupValues[1].uppercase() } }
}

/** Top-level rules of a stylesheet's text, split at braces (strings and comments skipped); `@import`-like statements end at their `;`. */
internal fun splitRules(t: String): MutableList<String> {
    val out = ArrayList<String>(); var depth = 0; var start = 0; var i = 0
    while (i < t.length) {
        val c = t[i]
        when {
            c == '/' && i + 1 < t.length && t[i + 1] == '*' -> { i = t.indexOf("*/", i + 2).let { if (it < 0) t.length else it + 1 } }
            c == '"' || c == '\'' -> { i++; while (i < t.length && t[i] != c) { if (t[i] == '\\') i++; i++ } }
            c == '{' -> depth++
            c == '}' -> { depth--; if (depth == 0) { out.add(t.substring(start, i + 1).trim()); start = i + 1 } }
            c == ';' && depth == 0 -> { out.add(t.substring(start, i + 1).trim()); start = i + 1 }   // @import, @charset
        }
        i++
    }
    return out.filter { it.isNotEmpty() }.toMutableList()
}

/** A CSSStyleSheet: the rules as text, which `insertRule`/`deleteRule` change and layout reads. */
internal abstract class SheetBase(proto: JSObject?) : JSObject(proto) {
    override val className get() = "CSSStyleSheet"
    abstract fun rules(): MutableList<String>
    abstract fun write(l: List<String>)
    /** Whether the sheet's rules can be changed through `insertRule`/`deleteRule` (a `<link>`'s cannot, here). */
    open val editable get() = true
}

/** A `<style>`/`<link>` element's CSSStyleSheet, minimally: rules are kept as text in the `<style>` element itself, which layout reads. */
internal class SheetObj(proto: JSObject?, val el: Element) : SheetBase(proto) {
    override fun rules(): MutableList<String> = if (!el.isHtml("style")) ArrayList() else splitRules(el.textContent)
    override fun write(l: List<String>) { el.children.toList().forEach { el.removeChild(it) }; el.appendChild((el.document ?: return).createTextNode(l.joinToString("\n"))) }
    override val editable get() = el.isHtml("style")
}

/**
 * `new CSSStyleSheet()`: a sheet no element owns. It applies where it is adopted (`adoptedStyleSheets` of a document or shadow root); the page parses
 * [text] when it styles, and [onChange] tells the document its rules changed ([Document.sheetsChanged]).
 */
internal class ConstructedSheet(proto: JSObject?, override var media: String, override var disabled: Boolean, val base: String) : SheetBase(proto), app.palladium.engine.dom.SheetSource {
    private var list = ArrayList<String>()
    var onChange: (() -> Unit)? = null
    override val text: String get() = list.joinToString("\n")
    override fun rules(): MutableList<String> = ArrayList(list)
    override fun write(l: List<String>) { list = ArrayList(l); onChange?.invoke() }
    fun replace(t: String) { list = ArrayList(splitRules(t).filter { !it.startsWith("@import") }); onChange?.invoke() }
    fun changed() { onChange?.invoke() }
}

private class ClassListObj(proto: JSObject?, val el: Element, val attr: String = "class", val supported: Set<String>? = null) : JSObject(proto) {
    override val className get() = "DOMTokenList"
    val toks: List<String> get() = (el.getAttribute(attr) ?: "").split(' ', '\t', '\n', '\r', '\u000c').filter { it.isNotEmpty() }.distinct()
}

/** style, classList, dataset, click(), geometry stubs and friends for elements. */
object ElementApis {
    fun install(r: Realm, elementProto: JSObject, wrapObj: (Element) -> JSObject, hub: EventHub, host: DomBindings.Host) = with(r) {
        fun el(t: Any?): Element = (t as? NodeObj)?.node as? Element ?: (t as? StyleObj)?.el ?: throw typeError("Illegal invocation")
        fun str(v: Any?) = JS.toStringSafe(v)

        // ---- style
        val styleProto = JSObject(objectProto)
        fun sty(t: Any?) = t as? StyleObj ?: throw typeError("Illegal invocation")
        accessor(styleProto, "cssText", { t, _, _ -> sty(t).el.getAttribute("style") ?: "" }) { t, a, _ -> sty(t).setCss(str(a.arg(0))); Undefined }
        getter(styleProto, "length") { t, _, _ -> sty(t).decls().size.toDouble() }
        method(styleProto, "getPropertyValue", 1) { t, a, _ -> sty(t).getProp(str(a.arg(0)).lowercase().let { if (it.startsWith("--")) str(a.arg(0)) else it }) }
        method(styleProto, "getPropertyPriority", 1) { t, a, _ -> sty(t).priority(str(a.arg(0)).lowercase()) }
        method(styleProto, "setProperty", 2) { t, a, _ -> sty(t).setProp(str(a.arg(0)).let { if (it.startsWith("--")) it else it.lowercase() }, str(a.arg(1)), str(a.arg(2)) == "important"); Undefined }
        method(styleProto, "removeProperty", 1) { t, a, _ -> val n = str(a.arg(0)).lowercase(); val old = sty(t).getProp(n); sty(t).setProp(n, ""); old }
        method(styleProto, "item", 1) { t, a, _ -> sty(t).decls().getOrNull(JS.toNumber(a.arg(0)).toInt())?.prop ?: "" }
        val styles = java.util.WeakHashMap<Element, StyleObj>()
        fun styleOf(e: Element) = styles.getOrPut(e) { StyleObj(styleProto, e) }
        getter(elementProto, "style") { t, _, _ -> styleOf(el(t)) }
        val computedProto = ComputedStyleObj.proto(r)
        val computed = java.util.WeakHashMap<Element, ComputedStyleObj>()
        global.defineData("getComputedStyle", native("getComputedStyle", 1) { _, a, _ -> val e = el(a.arg(0)); computed.getOrPut(e) { ComputedStyleObj(computedProto, e, host.geo) } }, PWC)

        // ---- classList
        val listProto = JSObject(objectProto)
        fun cl(t: Any?) = (t as? ClassListObj) ?: throw typeError("Illegal invocation")
        fun setClasses(e: ClassListObj, l: List<String>) = e.el.setAttribute(e.attr, l.joinToString(" "))
        fun tokens(a: Array<Any?>) = a.map { str(it).also { s -> if (s.isEmpty() || s.any(Char::isWhitespace)) throw makeException(syntaxErrorProto, "The token provided ('$s') is invalid.") } }
        method(listProto, "add", 1) { t, a, _ -> val e = cl(t); val cur = e.toks.toMutableList(); tokens(a).forEach { if (it !in cur) cur.add(it) }; setClasses(e, cur); Undefined }
        method(listProto, "remove", 1) { t, a, _ -> val e = cl(t); val rm = tokens(a); setClasses(e, e.toks.filter { it !in rm }); Undefined }
        method(listProto, "contains", 1) { t, a, _ -> str(a.arg(0)) in cl(t).toks }
        method(listProto, "toggle", 1) { t, a, _ ->
            val e = cl(t); val tk = tokens(arrayOf(a.arg(0))).first(); val has = tk in e.toks
            val want = if (a.arg(1) === Undefined) !has else JS.toBoolean(a.arg(1))
            if (want && !has) setClasses(e, e.toks + tk) else if (!want && has) setClasses(e, e.toks.filter { it != tk })
            want
        }
        method(listProto, "replace", 2) { t, a, _ ->
            val e = cl(t); val old = str(a.arg(0)); val l = e.toks
            if (old !in l) false else { setClasses(e, l.map { if (it == old) str(a.arg(1)) else it }.distinct()); true }
        }
        method(listProto, "item", 1) { t, a, _ -> cl(t).toks.getOrNull(JS.toNumber(a.arg(0)).toInt()) ?: JSNull }
        method(listProto, "toString", 0) { t, _, _ -> (cl(t).el.getAttribute(cl(t).attr) ?: "") }
        method(listProto, "forEach", 1) { t, a, _ -> val f = fnArg(a.arg(0), "forEach"); cl(t).toks.forEachIndexed { i, c -> call(f, a.arg(1), arrayOf(c, i.toDouble(), t)) }; Undefined }
        method(listProto, symIterator, "[Symbol.iterator]", 0) { t, _, _ -> val arr = newArray(cl(t).toks); call(arr.get(symIterator, arr), arr, NO_ARGS) }
        getter(listProto, "length") { t, _, _ -> cl(t).toks.size.toDouble() }
        accessor(listProto, "value", { t, _, _ -> (cl(t).el.getAttribute(cl(t).attr) ?: "") }) { t, a, _ -> cl(t).el.setAttribute(cl(t).attr, str(a.arg(0))); Undefined }
        method(listProto, "supports", 1) { t, a, _ -> val l = cl(t); val sup = l.supported ?: throw typeError("Failed to execute 'supports' on 'DOMTokenList': DOMTokenList has no supported tokens."); str(a.arg(0)).lowercase() in sup }
        val lists = java.util.WeakHashMap<Element, ClassListObj>()
        val symSandbox = JSSymbol("sandbox list")   // the token list is kept on the element's wrapper, out of sight
        val sandboxTokens = setOf("allow-downloads", "allow-forms", "allow-modals", "allow-orientation-lock", "allow-pointer-lock", "allow-popups", "allow-popups-to-escape-sandbox", "allow-presentation", "allow-same-origin", "allow-scripts", "allow-top-navigation", "allow-top-navigation-by-user-activation", "allow-top-navigation-to-custom-protocols")
        accessor(elementProto, "sandbox", { t, _, _ -> el(t).let { e -> if (e.isHtml("iframe")) ((t as JSObject).getOwnData(symSandbox) as? ClassListObj ?: ClassListObj(listProto, e, "sandbox", sandboxTokens).also { l -> t.defineData(symSandbox, l, PW) }) else Undefined } }) { t, a, _ -> el(t).let { e -> if (e.isHtml("iframe")) e.setAttribute("sandbox", str(a.arg(0))) else (t as JSObject).defineData("sandbox", a.arg(0), PWEC) }; Undefined }
        getter(elementProto, "classList") { t, _, _ -> el(t).let { e -> lists.getOrPut(e) { ClassListObj(listProto, e, "class") } } }

        // ---- CSSOM, minimally: style.sheet / link.sheet, document.styleSheets, insertRule (CSS-in-JS libraries write rules this way)
        val sheetProto = JSObject(objectProto)
        // CSSRule / CSSStyleRule exist so `rule instanceof CSSStyleRule` works (Google checks the sentinel rule it inserted); rules are plain objects over the text
        val cssRuleProto = JSObject(objectProto)
        val ruleProto = JSObject(cssRuleProto)
        val atRuleProto = JSObject(cssRuleProto)
        ctor("CSSRule", 0, cssRuleProto) { _, _, _ -> throw typeError("Illegal constructor") }
        ctor("CSSStyleRule", 0, ruleProto) { _, _, _ -> throw typeError("Illegal constructor") }
        ctor("CSSMediaRule", 0, atRuleProto) { _, _, _ -> throw typeError("Illegal constructor") }
        val sheets = java.util.WeakHashMap<Element, SheetObj>()
        fun sheetOf(e: Element) = sheets.getOrPut(e) { SheetObj(sheetProto, e) }
        fun sh(t: Any?) = t as? SheetBase ?: throw typeError("Illegal invocation")
        getter(sheetProto, "cssRules") { t, _, _ -> newArray(sh(t).rules().map { txt -> val at = txt.trimStart().startsWith("@"); JSObject(if (at) atRuleProto else ruleProto).also { it.defineData("cssText", txt, PWEC); it.defineData("type", if (at) 4.0 else 1.0, PWEC); if (!at) it.defineData("selectorText", txt.substringBefore('{').trim(), PWEC) } }) }
        getter(sheetProto, "rules") { t, _, _ -> val s = sh(t); s.get("cssRules", s) }
        getter(sheetProto, "ownerNode") { t, _, _ -> (sh(t) as? SheetObj)?.let { wrapObj(it.el) } ?: JSNull }
        getter(sheetProto, "href") { t, _, _ -> (sh(t) as? SheetObj)?.el?.getAttribute("href") ?: JSNull }
        accessor(sheetProto, "disabled", { t, _, _ -> (sh(t) as? ConstructedSheet)?.disabled ?: false }) { t, a, _ -> (sh(t) as? ConstructedSheet)?.let { it.disabled = JS.toBoolean(a.arg(0)); it.changed() }; Undefined }
        getter(sheetProto, "type") { _, _, _ -> "text/css" }
        getter(sheetProto, "ownerRule") { _, _, _ -> JSNull }
        getter(sheetProto, "parentStyleSheet") { _, _, _ -> JSNull }
        getter(sheetProto, "media") { t, _, _ -> (sh(t) as? ConstructedSheet)?.media ?: (sh(t) as? SheetObj)?.el?.getAttribute("media") ?: "" }
        method(sheetProto, "insertRule", 2) { t, a, _ ->
            val s = sh(t); val l = s.rules(); val i = if (a.arg(1) === Undefined) 0 else JS.toNumber(a.arg(1)).toInt()
            if (i < 0 || i > l.size) throw domError("Failed to execute 'insertRule' on 'CSSStyleSheet': The index provided ($i) is larger than the maximum index (${l.size}).", "IndexSizeError")
            if (s.editable) { l.add(i, str(a.arg(0))); s.write(l) }
            i.toDouble()
        }
        method(sheetProto, "addRule", 3) { t, a, _ ->
            val s = sh(t); val l = s.rules(); val i = if (a.arg(2) === Undefined) l.size else JS.toNumber(a.arg(2)).toInt().coerceIn(0, l.size)
            if (s.editable) { l.add(i, str(a.arg(0)) + " { " + str(a.arg(1)) + " }"); s.write(l) }
            -1.0
        }
        // new CSSStyleSheet({media, disabled, baseURL}), replaceSync(text), replace(text) -> Promise<sheet>: a sheet no element owns (adopted by a document or shadow root)
        val sheetCtor = ctor("CSSStyleSheet", 0, sheetProto) { _, a, nt ->
            if (nt == null) throw typeError("Failed to construct 'CSSStyleSheet': Please use the 'new' operator, this object constructor cannot be called as a function.")
            val o = a.arg(0) as? JSObject
            val media = o?.get("media", o)?.let { if (it === Undefined) "" else str(it) } ?: ""
            ConstructedSheet(protoFromCtor(nt, sheetProto), media, o?.let { JS.toBoolean(it.get("disabled", it)) } == true, o?.get("baseURL", o)?.let { if (it === Undefined) "" else str(it) } ?: "")
        }
        fun constructed(t: Any?, what: String) = t as? ConstructedSheet ?: throw domError("Failed to execute '$what' on 'CSSStyleSheet': Can't $what a non-constructed stylesheet.", "NotAllowedError")
        method(sheetProto, "replaceSync", 1) { t, a, _ -> constructed(t, "replaceSync").replace(str(a.arg(0))); Undefined }
        method(sheetProto, "replace", 1) { t, a, _ ->
            val cap = newPromiseCapability()
            try { constructed(t, "replace").replace(str(a.arg(0))); cap.resolve(t) } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }
        method(sheetProto, "removeRule", 1) { t, a, _ -> val s = sh(t); val l = s.rules(); val i = if (a.arg(0) === Undefined) 0 else JS.toNumber(a.arg(0)).toInt(); if (i in l.indices) { l.removeAt(i); s.write(l) }; Undefined }
        method(sheetProto, "deleteRule", 1) { t, a, _ ->
            val s = sh(t); val l = s.rules(); val i = JS.toNumber(a.arg(0)).toInt()
            if (i !in l.indices) throw domError("Failed to execute 'deleteRule' on 'CSSStyleSheet': The index provided ($i) is larger than the maximum index (${l.size - 1}).", "IndexSizeError")
            l.removeAt(i); s.write(l); Undefined
        }
        getter(elementProto, "sheet") { t, _, _ -> val e = el(t); if (e.isHtml("style") || (e.isHtml("link") && (e.getAttribute("rel") ?: "").lowercase().split(' ').contains("stylesheet"))) sheetOf(e) else if (e.isHtml("style", "link")) JSNull else Undefined }
        host.sheetOf = { sheetOf(it) }

        // ---- dataset
        val dsProto = JSObject(objectProto)
        val sets = java.util.WeakHashMap<Element, DatasetObj>()
        getter(elementProto, "dataset") { t, _, _ -> el(t).let { e -> sets.getOrPut(e) { DatasetObj(dsProto, e) } } }

        // ---- misc element behaviour and layout stubs (no layout information is exposed to scripts yet)
        // click(): the event, then the default action (a link navigates, a submit button submits, a checkbox toggles) unless a listener cancelled it
        method(elementProto, "click", 0) { t, _, _ ->
            val e = el(t)
            if (!e.hasAttribute("disabled") && hub.dispatch(wrapObj(e), hub.create("click", true, true, "MouseEvent", composed = true))) host.activate(e)
            Undefined
        }
        FormApis.install(r, elementProto, wrapObj, hub, host) { host.docUrl() }
        FrameApis.install(r, elementProto, host)
        // text selection is not modelled: these exist so a component that selects a field's text on open (MDN's search) doesn't fail
        for (n in listOf("select", "setSelectionRange", "setRangeText")) if (elementProto.getOwnProperty(n) == null) method(elementProto, n, 0) { _, _, _ -> Undefined }
        GeometryApis.install(r, elementProto, host, wrapObj)
        /** ParentNode methods work on elements and on fragments. */
        fun parentOf(t: Any?): app.palladium.engine.dom.Node = (t as? NodeObj)?.node?.takeIf { it is Element || it is DocumentFragment } ?: throw typeError("Illegal invocation")
        method(elementProto, "append", 1) { t, a, _ ->
            val e = parentOf(t); val d = e.document
            fun go() { for (x in a) { val n = (x as? NodeObj)?.node ?: d?.createTextNode(str(x)) ?: continue; if (n is DocumentFragment) n.children.toList().forEach { e.appendChild(it) } else e.appendChild(n) } }
            if (d != null) d.batch { go() } else go()
            Undefined
        }
        method(elementProto, "prepend", 1) { t, a, _ ->
            val e = parentOf(t); val d = e.document; val first = e.firstChild
            fun go() { for (x in a) { val n = (x as? NodeObj)?.node ?: d?.createTextNode(str(x)) ?: continue; if (n is DocumentFragment) n.children.toList().forEach { e.insertBefore(it, first) } else e.insertBefore(n, first) } }
            if (d != null) d.batch { go() } else go()
            Undefined
        }
    }
}

private val DATA_DASH = Regex("-([a-z])")
