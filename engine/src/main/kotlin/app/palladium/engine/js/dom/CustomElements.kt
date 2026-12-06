package app.palladium.engine.js.dom

import app.palladium.engine.dom.CustomNames
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.js.*

/** What `customElements.define` registered for one name: the class, the callbacks read from its prototype once, and the constructions in progress. */
class CeDefinition(val name: String, val ctor: JSObject, val observed: Set<String>, val connected: Any?, val disconnected: Any?, val adopted: Any?, val attributeChanged: Any?) {
    /** Elements being upgraded (the one `new` must return) or [AlreadyConstructed], innermost last: the spec's "construction stack". */
    val stack = ArrayList<Any>()
}
private object AlreadyConstructed

/**
 * Custom elements (HTML Standard, "custom elements"): `customElements.define/get/getName/whenDefined/upgrade`, classes extending `HTMLElement`
 * (made by `new`, by `createElement`, or by upgrading an element that is already in the document), and the reactions `connectedCallback`,
 * `disconnectedCallback` and `attributeChangedCallback`. Reactions run synchronously after the DOM operation that caused them (batched operations
 * such as inserting a fragment run them together afterwards), each one with its own queue so a callback's own DOM calls see the effects at once.
 * Not built: customized built-in elements (`is=`, `{extends}` throws NotSupportedError), `adoptedCallback` (a page has one document here, so a node
 * never changes document), form-associated elements and `ElementInternals`.
 */
class CustomElementsImpl(private val r: Realm, private val doc: Document, private val elementProto: JSObject, private val wrap: (Node?) -> Any?) : Document.CustomElementHook {
    private val defs = LinkedHashMap<String, CeDefinition>()
    private val byCtor = java.util.IdentityHashMap<JSObject, CeDefinition>()
    private val whenDefined = HashMap<String, PromiseCapability>()

    private class Reaction(val upgrade: CeDefinition?, val fn: Any?, val args: Array<Any?>)
    private var queue = ArrayDeque<Element>()
    private var perElement = java.util.IdentityHashMap<Element, ArrayDeque<Reaction>>()
    private fun enqueue(e: Element, rx: Reaction) { perElement.getOrPut(e) { queue.addLast(e); ArrayDeque() }.addLast(rx) }

    private fun str(v: Any?) = JS.toStringSafe(v)
    private fun elements(root: Node): Sequence<Element> = if (root is Element) sequenceOf(root) + (if ((root.document?.shadowCount ?: 0) > 0) root.deepDescendants() else root.descendants()) else emptySequence()

    // ---- reactions

    override fun inserted(root: Node) {
        for (e in elements(root)) {
            if (e.customState == 1) (e.customDef as? CeDefinition)?.connected?.let { enqueue(e, Reaction(null, it, NO_ARGS)) }
            else tryUpgrade(e)
        }
    }
    override fun removed(root: Node) {
        for (e in elements(root)) if (e.customState == 1) (e.customDef as? CeDefinition)?.disconnected?.let { enqueue(e, Reaction(null, it, NO_ARGS)) }
    }
    override fun attribute(e: Element, name: String, old: String?, value: String?) {
        val d = e.customDef as? CeDefinition ?: return
        val cb = d.attributeChanged ?: return
        if (name in d.observed) enqueue(e, Reaction(null, cb, arrayOf(name, old ?: JSNull, value ?: JSNull, JSNull)))
    }
    private fun tryUpgrade(e: Element) {
        if (e.customState != 0 || e.namespace != Element.HTML_NS) return
        defs[e.localName]?.let { enqueue(e, Reaction(it, null, NO_ARGS)) }
    }
    override fun flush() {
        while (true) {
            val e = queue.removeFirstOrNull() ?: break
            val q = perElement[e] ?: continue
            while (true) { val rx = q.removeFirstOrNull() ?: break; run(e, rx) }
            perElement.remove(e)
        }
    }
    private fun run(e: Element, rx: Reaction) {
        val savedQ = queue; val savedP = perElement; val savedDepth = doc.ceDepth
        queue = ArrayDeque(); perElement = java.util.IdentityHashMap(); doc.ceDepth = 0
        try {
            try {
                if (rx.upgrade != null) upgrade(e, rx.upgrade)
                else if (JS.isCallable(rx.fn)) r.call(rx.fn, wrap(e), rx.args)
            } catch (x: JSException) { r.reportError(x.value) }
            try { flush() } catch (x: JSException) { r.reportError(x.value) }
        } finally { queue = savedQ; perElement = savedP; doc.ceDepth = savedDepth }
    }

    /** "Upgrade an element": runs the constructor on the element that already exists; the reactions it queued (attributes, connected) follow it. */
    private fun upgrade(e: Element, def: CeDefinition) {
        if (e.customState != 0) return
        e.customDef = def; e.customState = 2
        for ((k, v) in e.attrs.entries.toList()) if (k in def.observed && def.attributeChanged != null) enqueue(e, Reaction(null, def.attributeChanged, arrayOf(k, JSNull, v, JSNull)))
        if (e.isConnected) def.connected?.let { enqueue(e, Reaction(null, it, NO_ARGS)) }
        val wrapper = wrap(e)
        def.stack.add(e)
        val result = try { r.construct(def.ctor, NO_ARGS) }
        catch (x: JSException) { e.customDef = null; perElement.remove(e); throw x }
        finally { def.stack.removeAt(def.stack.size - 1) }
        if (result !== wrapper) { e.customDef = null; e.customState = 2; perElement.remove(e); throw r.typeError("Failed to upgrade <${e.localName}>: the constructor returned a different object") }
        e.customState = 1
        doc.formStateChanged(e)   // `:defined` changed: restyle it
    }

    /** `document.createElement(name)` with a definition: builds the element by running the class's constructor now; null when there is no definition. */
    fun createElement(name: String): Any? {
        val def = defs[name.lowercase()] ?: return null
        val made = try { r.construct(def.ctor, NO_ARGS) }
        catch (x: JSException) { r.reportError(x.value); return wrap(doc.createElement(name).also { it.customState = 2 }) }
        val n = (made as? NodeObj)?.node as? Element
        if (n == null || n.localName != def.name || n.parent != null || n.children.isNotEmpty() || n.attrs.isNotEmpty())
            throw r.domError("The result of constructing <${def.name}> is not a valid new element", "NotSupportedError")
        return made
    }

    /** Elements made by cloning or importing are upgraded at once, connected or not. */
    fun upgradeTree(root: Node) {
        if (defs.isEmpty()) return
        for (e in elements(root)) tryUpgrade(e)
        flush()
    }

    // ---- the JS surface

    fun install() = with(r) {
        val illegal: NativeImpl = { _, _, _ -> throw typeError("Illegal constructor") }
        ctor("Element", 0, elementProto, illegal)
        lateinit var htmlElement: NativeFunction
        htmlElement = ctor("HTMLElement", 0, elementProto) { _, _, nt ->
            if (nt == null || nt === htmlElement) throw typeError("Illegal constructor")
            val def = byCtor[nt] ?: throw typeError("Illegal constructor")
            val proto = protoFromCtor(nt, elementProto)
            if (def.stack.isEmpty()) {
                val e = doc.createElement(def.name); e.customDef = def; e.customState = 1
                NodeObj(proto, e).also { e.userData = it }
            } else {
                val top = def.stack.last()
                if (top === AlreadyConstructed) throw typeError("This instance is already constructed")
                val w = wrap(top as Element) as NodeObj
                w.setProto(proto)
                def.stack[def.stack.size - 1] = AlreadyConstructed
                w
            }
        }

        val regProto = JSObject(objectProto)
        nativeCtor("CustomElementRegistry", 0, illegal).also { it.defineData("prototype", regProto, 0); regProto.defineData("constructor", it, PWC); global.defineData("CustomElementRegistry", it, PWC) }
        regProto.defineData(symToStringTag, "CustomElementRegistry", PC)
        val registry = JSObject(regProto)
        global.defineData("customElements", registry, PWC)
        fun invalidName(fn: String, name: String) = domError("Failed to execute '$fn' on 'CustomElementRegistry': \"$name\" is not a valid custom element name", "SyntaxError")
        method(regProto, "define", 2) { _, a, _ ->
            val name = str(a.arg(0)); val ctor = a.arg(1)
            if (!JS.isConstructor(ctor)) throw typeError("Failed to execute 'define' on 'CustomElementRegistry': parameter 2 is not of type 'Function'.")
            ctor as JSObject
            if (!CustomNames.isValid(name)) throw invalidName("define", name)
            if (name in defs) throw domError("Failed to execute 'define' on 'CustomElementRegistry': the name \"$name\" has already been used with this registry", "NotSupportedError")
            if (byCtor.containsKey(ctor)) throw domError("Failed to execute 'define' on 'CustomElementRegistry': this constructor has already been used with this registry", "NotSupportedError")
            val opts = a.arg(2)
            if (opts is JSObject && opts.get("extends", opts) !== Undefined) throw domError("Failed to execute 'define' on 'CustomElementRegistry': customized built-in elements are not supported", "NotSupportedError")
            val proto = ctor.get("prototype", ctor) as? JSObject ?: throw typeError("The custom element constructor's prototype is not an object")
            fun callback(n: String): Any? { val v = proto.get(n, proto); if (v === Undefined) return null; if (!JS.isCallable(v)) throw typeError("The '$n' property of the custom element's prototype is not a function"); return v }
            val connected = callback("connectedCallback"); val disconnected = callback("disconnectedCallback"); val adopted = callback("adoptedCallback"); val changed = callback("attributeChangedCallback")
            val observed = LinkedHashSet<String>()
            if (changed != null) { val oa = ctor.get("observedAttributes", ctor); if (oa !== Undefined) vm.iterate(oa) { observed.add(str(it)); true } }
            val def = CeDefinition(name, ctor, observed, connected, disconnected, adopted, changed)
            defs[name] = def; byCtor[ctor] = def
            doc.customElements = this@CustomElementsImpl
            // elements already in the document with this name are upgraded, in tree order
            doc.documentElement?.let { root -> (sequenceOf(root) + root.deepDescendants()).filter { it.namespace == Element.HTML_NS && it.localName == name && it.customState == 0 }.toList() }
                ?.forEach { enqueue(it, Reaction(def, null, NO_ARGS)) }
            flush()
            whenDefined.remove(name)?.resolve(ctor)
            Undefined
        }
        method(regProto, "get", 1) { _, a, _ -> defs[str(a.arg(0))]?.ctor ?: Undefined }
        method(regProto, "getName", 1) { _, a, _ -> (a.arg(0) as? JSObject)?.let { byCtor[it]?.name } ?: JSNull }
        method(regProto, "whenDefined", 1) { _, a, _ ->
            val name = str(a.arg(0)); val cap = newPromiseCapability()
            when {
                !CustomNames.isValid(name) -> cap.reject(invalidName("whenDefined", name).value)
                defs[name] != null -> cap.resolve(defs[name]!!.ctor)
                else -> return@method whenDefined.getOrPut(name) { cap }.promise
            }
            cap.promise
        }
        method(regProto, "upgrade", 1) { _, a, _ ->
            val root = (a.arg(0) as? NodeObj)?.node ?: throw typeError("Failed to execute 'upgrade' on 'CustomElementRegistry': parameter 1 is not of type 'Node'.")
            for (e in elements(root)) tryUpgrade(e)
            flush(); Undefined
        }
    }
}
