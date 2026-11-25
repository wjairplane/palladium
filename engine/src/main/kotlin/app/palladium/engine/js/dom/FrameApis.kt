package app.palladium.engine.js.dom

import app.palladium.engine.dom.Element
import app.palladium.engine.js.*

/** What an iframe element's scripts need from the page layer: the window and document of the browsing context it holds. */
interface FrameBridge {
    /** The WindowProxy of [e]'s browsing context (null if it has none: not connected, over the limits). */
    fun windowOf(e: Element): Any?
    /** The document of [e]'s browsing context as [viewer] may see it: null for another origin. */
    fun documentOf(e: Element, viewer: Realm): Any?
}

/** The scripting surface of `<iframe>`: `contentWindow`, `contentDocument` and the attributes that are plain strings. */
object FrameApis {
    fun install(r: Realm, elementProto: JSObject, host: DomBindings.Host) = with(r) {
        fun el(t: Any?): Element = (t as? NodeObj)?.node as? Element ?: throw typeError("Illegal invocation")
        fun frameEl(e: Element) = e.isHtml("iframe", "frame")
        accessor(elementProto, "contentWindow", { t, _, _ -> val e = el(t); if (!frameEl(e)) Undefined else if (!e.isConnected) JSNull else host.frames?.windowOf(e) ?: JSNull }) { t, a, _ -> (t as JSObject).defineData("contentWindow", a.arg(0), PWEC); Undefined }
        accessor(elementProto, "contentDocument", { t, _, _ -> val e = el(t); if (!frameEl(e)) Undefined else if (!e.isConnected) JSNull else host.frames?.documentOf(e, this) ?: JSNull }) { t, a, _ -> (t as JSObject).defineData("contentDocument", a.arg(0), PWEC); Undefined }
        method(elementProto, "getSVGDocument", 0) { t, _, _ -> val e = el(t); if (!frameEl(e)) Undefined else JSNull }
        fun reflect(name: String, attr: String = name.lowercase(), tags: Set<String> = setOf("iframe", "frame")) = accessor(elementProto, name, { t, _, _ -> el(t).let { e -> if (e.localName in tags) e.getAttribute(attr) ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.localName in tags) e.setAttribute(attr, JS.toStringSafe(a.arg(0))) else (t as JSObject).defineData(name, a.arg(0), PWEC) }; Undefined
        }
        reflect("srcdoc"); reflect("allow"); reflect("sandbox")
        // `name` is also a form control's and a link target's; an iframe's names the browsing context
        if (elementProto.getOwnProperty("name") == null) accessor(elementProto, "name", { t, _, _ -> el(t).let { e -> if (e.isHtml("iframe", "frame", "a", "input", "button", "select", "textarea", "form", "meta", "img", "map", "object", "embed", "param", "output", "fieldset", "slot", "details")) e.getAttribute("name") ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("iframe", "frame", "a", "input", "button", "select", "textarea", "form", "meta", "img", "map", "object", "embed", "param", "output", "fieldset", "slot", "details")) e.setAttribute("name", JS.toStringSafe(a.arg(0))) else (t as JSObject).defineData("name", a.arg(0), PWEC) }; Undefined }
        accessor(elementProto, "allowFullscreen", { t, _, _ -> el(t).let { e -> if (e.isHtml("iframe")) e.hasAttribute("allowfullscreen") else Undefined } }) { t, a, _ ->
            val e = el(t); if (e.isHtml("iframe")) { if (JS.toBoolean(a.arg(0))) e.setAttribute("allowfullscreen", "") else e.removeAttribute("allowfullscreen") } else (t as JSObject).defineData("allowFullscreen", a.arg(0), PWEC); Undefined }
    }
}
