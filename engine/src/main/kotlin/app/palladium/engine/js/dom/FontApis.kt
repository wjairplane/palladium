package app.palladium.engine.js.dom

import app.palladium.engine.css.Shorthands
import app.palladium.engine.css.StyleBuilder
import app.palladium.engine.dom.Document
import app.palladium.engine.font.*
import app.palladium.engine.js.*
import app.palladium.engine.layout.FontSpec
import java.util.IdentityHashMap

/** A `FontFace`: the engine's face plus the descriptor strings the script sees and a syntax error from the constructor, if any. */
class FontFaceObj(proto: JSObject?, val face: WebFontSet.Face, val props: MutableMap<String, String>, var syntaxError: String?) : JSObject(proto) {
    var loadedPromise: PromiseCapability? = null
    override val className get() = "FontFace"
}
class FontFaceSetObj(proto: JSObject?) : JSObject(proto) { override val className get() = "FontFaceSet" }

/**
 * `document.fonts` (FontFaceSet: `ready`, `status`, `load`, `check`, `add`/`delete`/`clear`/`has`, iteration, `loading`/`loadingdone`/`loadingerror`)
 * and the `FontFace` constructor (family, source as a CSS `src` list or as font data, descriptors; `load()`, `loaded`, `status`) over the page's
 * [WebFontSet]. Honest limits: `font-display` is not modelled (every face swaps in), `ready` resolves at once on a page whose first layout has not
 * asked for any font yet, and `FontFace` descriptors changed after construction only take effect while the face is unloaded.
 */
object FontApis {
    private val DESCRIPTORS = listOf("style" to "font-style", "weight" to "font-weight", "stretch" to "font-stretch", "unicodeRange" to "unicode-range", "display" to "font-display", "variationSettings" to "font-variation-settings")

    fun install(r: Realm, doc: Document, host: DomBindings.Host, set: WebFontSet, sync: () -> Unit = {}) = with(r) {
        fun str(v: Any?) = JS.toStringSafe(v)
        val faceProto = JSObject(objectProto)
        val setProto = JSObject(objectProto)
        host.hub.installTargetMethods(setProto)
        val objs = IdentityHashMap<WebFontSet.Face, FontFaceObj>()

        fun statusName(f: FontFaceObj) = if (f.syntaxError != null) "error" else when (f.face.status.get()) { WebFontSet.LOADING -> "loading"; WebFontSet.LOADED -> "loaded"; WebFontSet.FAILED -> "error"; else -> "unloaded" }
        fun networkError() = domError("A network error occurred.", "NetworkError")
        fun syntax(msg: String) = domError(msg, "SyntaxError")

        fun fmt(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else v.toString()
        /** The JS object of an engine face (CSS-declared faces get theirs on first use). */
        fun objOf(face: WebFontSet.Face): FontFaceObj = objs.getOrPut(face) {
            val d = face.def
            FontFaceObj(faceProto, face, linkedMapOf("family" to d.family, "style" to (when (d.style) { FontFaceDef.Style.NORMAL -> "normal"; FontFaceDef.Style.ITALIC -> "italic"; else -> "oblique" }),
                "weight" to (if (d.weightMin == d.weightMax) fmt(d.weightMin) else "${fmt(d.weightMin)} ${fmt(d.weightMax)}"), "stretch" to (if (d.stretchMin == d.stretchMax) "${fmt(d.stretchMin)}%" else "${fmt(d.stretchMin)}% ${fmt(d.stretchMax)}%"),
                "unicodeRange" to (if (d.fullRange) "U+0-10FFFF" else d.unicodeRanges.toList().chunked(2).joinToString(", ") { (a, b) -> if (a == b) "U+%X".format(a) else "U+%X-%X".format(a, b) }),
                "display" to d.display, "variationSettings" to d.variationSettings.ifEmpty { "normal" }, "variant" to "normal", "featureSettings" to "normal"), null)
        }

        /** A promise that settles on the script thread when [face] has loaded or failed. */
        fun settledPromise(o: FontFaceObj, withFace: Boolean): JSObject {
            val cap = newPromiseCapability()
            if (o.syntaxError != null) { cap.reject(syntax(o.syntaxError!!).value); return cap.promise }
            o.face.settled.whenComplete { _, _ -> host.layout.post {
                if (o.face.status.get() == WebFontSet.LOADED) cap.resolve(o) else cap.reject(networkError().value)
                runMicrotasks()
            } }
            return cap.promise
        }

        fun face(t: Any?) = t as? FontFaceObj ?: throw typeError("Illegal invocation")
        for ((js, _) in DESCRIPTORS) accessor(faceProto, js, { t, _, _ -> face(t).props[js] ?: "normal" }) { t, a, _ ->
            val o = face(t); val v = str(a.arg(0))
            val trial = HashMap<String, String>(); trial["font-family"] = o.props["family"]!!; trial["src"] = "local(x)"
            val cssName = DESCRIPTORS.first { it.first == js }.second
            trial[cssName] = v
            if (FontFaceDef.fromDescriptors(trial, true) == null) throw syntax("Failed to set '$js' on 'FontFace': '$v' is not a valid value.")
            o.props[js] = v
            Undefined
        }
        accessor(faceProto, "family", { t, _, _ -> face(t).props["family"] }) { t, a, _ ->
            val v = str(a.arg(0)); if (FontFaceDef.parseFamily(v) == null) throw syntax("Failed to set 'family' on 'FontFace': '$v' is not a valid value."); face(t).props["family"] = v; Undefined
        }
        for (n in listOf("variant", "featureSettings")) accessor(faceProto, n, { t, _, _ -> face(t).props[n] ?: "normal" }) { t, a, _ -> face(t).props[n] = str(a.arg(0)); Undefined }
        getter(faceProto, "status") { t, _, _ -> statusName(face(t)) }
        getter(faceProto, "loaded") { t, _, _ -> val o = face(t); o.loadedPromise?.promise ?: newPromiseCapability().also { cap ->
            o.loadedPromise = cap
            // settles when the face does (a face that was never asked to load keeps it pending, as in browsers)
            if (o.syntaxError != null) cap.reject(syntax(o.syntaxError!!).value)
            else o.face.settled.whenComplete { _, _ -> host.layout.post { if (o.face.status.get() == WebFontSet.LOADED) cap.resolve(o) else cap.reject(networkError().value); runMicrotasks() } }
        }.promise }
        method(faceProto, "load", 0) { t, _, _ ->
            val o = face(t)
            if (o.syntaxError == null) { o.face.def = rebuildDef(o) ?: o.face.def; set.load(o.face) }
            settledPromise(o, true)
        }
        faceProto.defineData(symToStringTag, "FontFace", PC)

        fun makeFace(a: Array<Any?>, nt: Any?): JSObject {
            if (a.size < 2) throw typeError("Failed to construct 'FontFace': 2 arguments required, but only ${a.size} present.")
            val family = str(a.arg(0)); val src = a.arg(1); val desc = a.arg(2) as? JSObject
            val props = linkedMapOf("family" to family, "style" to "normal", "weight" to "normal", "stretch" to "normal", "unicodeRange" to "U+0-10FFFF", "display" to "auto", "variationSettings" to "normal", "variant" to "normal", "featureSettings" to "normal")
            if (desc != null) for (k in props.keys.toList()) if (k != "family") desc.get(k, desc).let { if (it !== Undefined) props[k] = str(it) }
            val css = HashMap<String, String>()
            css["font-family"] = family
            for ((js, c) in DESCRIPTORS) props[js]?.takeIf { it != "normal" && !(js == "display" && it == "auto") && !(js == "unicodeRange" && it.startsWith("U+0-10FFFF")) }?.let { css[c] = it }
            var bytes: ByteArray? = null
            when (src) {
                is JSArrayBuffer -> bytes = src.data.copyOf()
                is JSTypedArray -> bytes = src.buffer.data.copyOfRange(src.byteOffset, src.byteOffset + src.length * src.kind.size)
                is JSDataView -> bytes = src.buffer.data.copyOfRange(src.byteOffset, src.byteOffset + src.byteLength)
                else -> css["src"] = str(src)
            }
            var err: String? = null
            // every descriptor the script gave must be valid CSS for its descriptor
            for ((js, c) in DESCRIPTORS) props[js]?.let { v -> if (v != "normal" && css[c] == null && !(js == "display" && v == "auto")) { val t = HashMap(css); t[c] = v; t["src"] = css["src"] ?: "local(x)"; if (FontFaceDef.fromDescriptors(t, true) == null) err = "'$v' is not a valid value for '$js'" } }
            val def = FontFaceDef.fromDescriptors(css, requireSrc = bytes == null)
            val dummy = FontFaceDef(FontFaceDef.parseFamily(family) ?: "invalid", emptyList())
            if (def == null && err == null) err = if (FontFaceDef.parseFamily(family) == null) "The value provided ('$family') could not be parsed as a font family." else "The source provided ('${str(src).take(60)}') could not be parsed as a value list."
            val f = WebFontSet.Face(def ?: dummy)
            f.provided = bytes
            val o = FontFaceObj(protoFromCtor(nt as? JSObject ?: faceProto, faceProto), f, props, err)
            objs[f] = o
            if (bytes != null && err == null) set.load(f)       // data is parsed right away
            return o
        }
        val faceCtor = ctor("FontFace", 3, faceProto) { _, a, nt -> makeFace(a, nt) }

        // ---- FontFaceSet
        val setObj = FontFaceSetObj(setProto)
        var status = "loaded"
        var readyCap: PromiseCapability = newPromiseCapability().also { it.resolve(setObj) }
        var failedSince = ArrayList<WebFontSet.Face>(); var settledSince = ArrayList<WebFontSet.Face>()
        setProto.defineData("onloading", JSNull, PWEC); setProto.defineData("onloadingdone", JSNull, PWEC); setProto.defineData("onloadingerror", JSNull, PWEC)
        fun fire(type: String, faces: List<WebFontSet.Face>) {
            isolate { host.hub.dispatch(setObj, host.hub.create(type, false, false, "FontFaceSetLoadEvent").also { ev -> ev.defineData("fontfaces", newArray(faces.map { objOf(it) }), PWEC) }) }
            runMicrotasks()
        }
        val known = IdentityHashMap<WebFontSet.Face, Boolean>()
        /** Script thread: compare the loading state with what scripts were told. */
        fun refresh() {
            val loading = set.loadingFaces.get() > 0
            if (loading && status == "loaded") { status = "loading"; readyCap = newPromiseCapability(); settledSince = ArrayList(); failedSince = ArrayList(); fire("loading", emptyList()) }
            else if (!loading && status == "loading") {
                status = "loaded"
                val faces = set.faces().filter { it.status.get() == WebFontSet.LOADED || it.status.get() == WebFontSet.FAILED }.filter { known.put(it, true) == null }
                val bad = faces.filter { it.status.get() == WebFontSet.FAILED }
                fire("loadingdone", faces.filter { it.status.get() == WebFontSet.LOADED })
                if (bad.isNotEmpty()) fire("loadingerror", bad)
                readyCap.resolve(setObj)
                runMicrotasks()
            }
        }
        set.onActivity = { host.layout.post { refresh() } }

        fun fset(t: Any?): FontFaceSetObj { sync(); return t as? FontFaceSetObj ?: throw typeError("Illegal invocation") }
        getter(setProto, "status") { t, _, _ -> fset(t); status }
        getter(setProto, "ready") { t, _, _ -> fset(t); readyCap.promise }
        getter(setProto, "size") { t, _, _ -> fset(t); set.effectiveFaces().size.toDouble() }
        method(setProto, "add", 1) { t, a, _ -> fset(t); val f = a.arg(0) as? FontFaceObj ?: throw typeError("Failed to execute 'add' on 'FontFaceSet': parameter 1 is not of type 'FontFace'.")
            if (f.syntaxError != null) throw domError("Failed to execute 'add' on 'FontFaceSet': Cannot add a FontFace with a syntax error.", "InvalidModificationError")
            f.face.def = rebuildDef(f) ?: f.face.def; set.addScriptFace(f.face); t }
        method(setProto, "delete", 1) { t, a, _ -> fset(t); val f = a.arg(0) as? FontFaceObj; if (f != null && f.face.fromScript) { set.removeScriptFace(f.face); true } else false }
        method(setProto, "has", 1) { t, a, _ -> fset(t); val f = a.arg(0) as? FontFaceObj; f != null && set.effectiveFaces().any { it === f.face } }
        method(setProto, "clear", 0) { t, _, _ -> fset(t); set.clearScriptFaces(); Undefined }
        fun list() = newArray(set.effectiveFaces().map { objOf(it) })
        val valuesFn = method(setProto, "values", 0) { t, _, _ -> fset(t); val arr = list(); call(arrayProto.get("values", arrayProto), arr, emptyArray()) }
        setProto.defineData("keys", valuesFn, PWC); setProto.defineData(symIterator, valuesFn, PWC)
        method(setProto, "entries", 0) { t, _, _ -> fset(t); val l = set.effectiveFaces().map { objOf(it) }; call(arrayProto.get("values", arrayProto), newArray(l.map { newArray(listOf(it, it)) }), emptyArray()) }
        method(setProto, "forEach", 1) { t, a, _ -> fset(t); val cb = fnArg(a.arg(0), "forEach"); for (f in set.effectiveFaces()) call(cb, a.arg(1), arrayOf(objOf(f), objOf(f), t)); Undefined }

        /** A font shorthand as the FontFaceSet methods take it (`"italic 700 16px 'Name', serif"`) to a spec; a SyntaxError if it isn't one. */
        fun specOf(font: String, fn: String): FontSpec {
            val m = LinkedHashMap<String, String>()
            Shorthands.expand("font", font, m)
            val fam = m["font-family"]; val size = m["font-size"]
            if (font.isBlank() || fam.isNullOrBlank() || size.isNullOrBlank()) throw syntax("Failed to execute '$fn' on 'FontFaceSet': Could not resolve '$font' as a font.")
            val px = Regex("^([0-9.]+)(px|pt|em|rem)?").find(size)?.let { mm -> val n = mm.groupValues[1].toDoubleOrNull() ?: 16.0; when (mm.groupValues[2]) { "pt" -> n * 4 / 3; "em", "rem" -> n * 16; else -> n } } ?: 16.0
            val wRaw = (m["font-weight"] ?: "normal").lowercase()
            val w = when (wRaw) { "normal" -> 400; "bold", "bolder" -> 700; "lighter" -> 300; else -> wRaw.toDoubleOrNull()?.toInt() ?: 400 }
            val st = (m["font-style"] ?: "normal").lowercase()
            return FontSpec(StyleBuilder.families(fam), px, w, st == "italic" || st.startsWith("oblique"), false, FontFaceDef.stretchPercent(m["font-stretch"] ?: "normal"), "")
        }
        fun codePoints(text: String): List<Int> = text.codePoints().toArray().toList()

        method(setProto, "check", 1) { t, a, _ ->
            fset(t)
            val spec = specOf(str(a.arg(0)), "check"); val text = if (a.arg(1) === Undefined) " " else str(a.arg(1))
            val res = set.resolve(spec) ?: return@method true
            codePoints(text).all { cp -> res.matchFor(cp)?.let { it.status.get() == WebFontSet.LOADED } ?: true }
        }
        method(setProto, "load", 1) { t, a, _ ->
            fset(t)
            val cap = newPromiseCapability()
            val spec = try { specOf(str(a.arg(0)), "load") } catch (e: JSException) { cap.reject(e.value); return@method cap.promise }
            val text = if (a.arg(1) === Undefined) " " else str(a.arg(1))
            val res = set.resolve(spec)
            val faces = if (res == null) emptyList() else codePoints(text).mapNotNull { res.matchFor(it) }.distinct()
            for (f in faces) set.load(f)
            if (faces.isEmpty()) { cap.resolve(newArray()); return@method cap.promise }
            val all = java.util.concurrent.CompletableFuture.allOf(*faces.map { it.settled }.toTypedArray())
            all.whenComplete { _, _ -> host.layout.post {
                if (faces.all { it.status.get() == WebFontSet.LOADED }) cap.resolve(newArray(faces.map { objOf(it) })) else cap.reject(networkError().value)
                runMicrotasks()
            } }
            cap.promise
        }
        setProto.defineData(symToStringTag, "FontFaceSet", PC)
        ctor("FontFaceSet", 0, setProto) { _, _, _ -> throw typeError("Illegal constructor") }
        (host.wrap(doc) as? JSObject)?.defineData("fonts", setObj, PWC)
        faceCtor
    }

    /** The face's engine definition from the descriptor strings its object shows now (after a script changed them). */
    private fun rebuildDef(o: FontFaceObj): FontFaceDef? {
        val d = HashMap<String, String>()
        d["font-family"] = o.props["family"] ?: return null
        for ((js, c) in DESCRIPTORS) o.props[js]?.let { if (it != "normal" && !(js == "display" && it == "auto") && !(js == "unicodeRange" && it.startsWith("U+0-10FFFF"))) d[c] = it }
        val old = o.face.def
        if (old.sources.isEmpty() && o.face.provided == null && o.face.status.get() != WebFontSet.UNLOADED) return old
        return FontFaceDef.fromDescriptors(d + ("src" to "local(x)"), true)?.let { n -> FontFaceDef(n.family, old.sources, n.weightMin, n.weightMax, n.style, n.obliqueMin, n.obliqueMax, n.stretchMin, n.stretchMax, n.unicodeRanges, n.display, n.variationSettings) }
    }
}
