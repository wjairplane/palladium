package app.palladium.engine.js.dom

import app.palladium.engine.browser.Forms
import app.palladium.engine.dom.Element
import app.palladium.engine.js.*
import app.palladium.engine.layout.UrlUtil

/**
 * Forms for scripts: `form.elements`, `action`/`method`/`enctype`, `submit()`, `requestSubmit()`, `reset()`, validity, `control.form`, and
 * `focus()`/`blur()` with the focus events. All elements share one prototype here, so each member answers `undefined` for elements it
 * doesn't belong to (a function is returned only for a form, a field for the controls).
 */
object FormApis {
    private val FOCUSABLE_TAGS = setOf("a", "area", "button", "input", "select", "textarea", "summary", "iframe")
    fun focusable(e: Element): Boolean {
        if (e.hasAttribute("disabled")) return false
        if (e.isHtml("input") && Forms.inputType(e) == "hidden") return false
        if (e.isHtml("a", "area") && !e.hasAttribute("href") && !e.hasAttribute("tabindex")) return false
        return e.localName in FOCUSABLE_TAGS || e.hasAttribute("tabindex") || (e.getAttribute("contenteditable") ?: "").let { it.isEmpty() && e.hasAttribute("contenteditable") || it == "true" }
    }

    /** `required` controls with nothing entered (what a browser's constraint validation stops a submit for). */
    fun invalidControls(form: Element): List<Element> = Forms.controls(form).filter { c ->
        !c.hasAttribute("disabled") && c.hasAttribute("required") && when {
            c.isHtml("input") -> when (Forms.inputType(c)) { "checkbox" -> !Forms.isChecked(c); "radio" -> Forms.controls(form).none { it.isHtml("input") && Forms.inputType(it) == "radio" && it.getAttribute("name") == c.getAttribute("name") && Forms.isChecked(it) }
                "hidden", "submit", "button", "reset", "image" -> false; else -> Forms.value(c).isEmpty() }
            c.isHtml("textarea") -> Forms.value(c).isEmpty()
            c.isHtml("select") -> Forms.value(c).isEmpty()
            else -> false
        }
    }

    fun install(r: Realm, elementProto: JSObject, wrapObj: (Element) -> JSObject, hub: EventHub, host: DomBindings.Host, docUrl: () -> String) = with(r) {
        fun el(t: Any?): Element = (t as? NodeObj)?.node as? Element ?: throw typeError("Illegal invocation")
        fun str(v: Any?) = JS.toStringSafe(v)
        fun isForm(e: Element) = e.isHtml("form")
        fun doc(e: Element) = e.document

        // ---- focus
        fun focusTo(e: Element?) {
            val d = (e ?: return).document ?: return
            val old = d.focusedElement
            if (old === e) return
            d.focusedElement = e
            hub.focusMoved(old, e)
        }
        method(elementProto, "focus", 0) { t, _, _ -> val e = el(t); if (focusable(e) && e.isConnected) focusTo(e); Undefined }
        method(elementProto, "blur", 0) { t, _, _ ->
            val e = el(t); val d = doc(e)
            if (d != null && d.focusedElement === e) { d.focusedElement = null; hub.focusMoved(e, null) }
            Undefined
        }

        // ---- form members
        getter(elementProto, "elements") { t, _, _ -> val e = el(t)
            if (!isForm(e)) Undefined else newArray(Forms.controls(e).filter { !(it.isHtml("input") && Forms.inputType(it) == "image") }.map { wrapObj(it) }).also { arr ->
                for (c in Forms.controls(e)) for (k in listOfNotNull(c.getAttribute("name"), c.id.ifEmpty { null })) if (k.isNotEmpty() && k.toIntOrNull() == null && arr.getOwnProperty(k) == null) arr.defineData(k, wrapObj(c), PWC)
            } }
        getter(elementProto, "form") { t, _, _ -> val e = el(t)
            if (e.isHtml("input", "button", "select", "textarea", "fieldset", "output", "object", "label")) Forms.formOf(e)?.let { wrapObj(it) } ?: JSNull else Undefined }
        for (n in listOf("action")) accessor(elementProto, n, { t, _, _ -> val e = el(t); if (isForm(e)) (e.getAttribute("action") ?: "").let { if (it.isEmpty()) docUrl() else UrlUtil.resolve(docUrl(), it) } else if (e.isHtml("input", "button") && e.hasAttribute("formaction")) UrlUtil.resolve(docUrl(), e.getAttribute("formaction")!!) else Undefined }) { t, a, _ ->
            val e = el(t); if (isForm(e)) e.setAttribute("action", str(a.arg(0))) else (t as JSObject).defineData(n, a.arg(0), PWEC); Undefined }
        accessor(elementProto, "method", { t, _, _ -> val e = el(t); if (isForm(e)) (e.getAttribute("method") ?: "get").lowercase().let { if (it == "post" || it == "dialog") it else "get" } else Undefined }) { t, a, _ ->
            val e = el(t); if (isForm(e)) e.setAttribute("method", str(a.arg(0))) else (t as JSObject).defineData("method", a.arg(0), PWEC); Undefined }
        for (n in listOf("enctype", "encoding")) accessor(elementProto, n, { t, _, _ -> val e = el(t); if (isForm(e)) (e.getAttribute("enctype") ?: "application/x-www-form-urlencoded").lowercase().let { if (it == "multipart/form-data" || it == "text/plain") it else "application/x-www-form-urlencoded" } else Undefined }) { t, a, _ ->
            val e = el(t); if (isForm(e)) e.setAttribute("enctype", str(a.arg(0))) else (t as JSObject).defineData(n, a.arg(0), PWEC); Undefined }
        accessor(elementProto, "noValidate", { t, _, _ -> val e = el(t); if (isForm(e)) e.hasAttribute("novalidate") else Undefined }) { t, a, _ ->
            val e = el(t); if (isForm(e)) { if (JS.toBoolean(a.arg(0))) e.setAttribute("novalidate", "") else e.removeAttribute("novalidate") } else (t as JSObject).defineData("noValidate", a.arg(0), PWEC); Undefined }
        if (elementProto.getOwnProperty("target") == null) accessor(elementProto, "target", { t, _, _ -> el(t).let { e -> if (e.isHtml("form", "a", "area", "base")) e.getAttribute("target") ?: "" else Undefined } }) { t, a, _ ->
            val e = el(t); if (e.isHtml("form", "a", "area", "base")) e.setAttribute("target", str(a.arg(0))) else (t as JSObject).defineData("target", a.arg(0), PWEC); Undefined }

        fun formMethod(name: String, len: Int, body: (Element, Array<Any?>) -> Any?) {
            val fn = native(name, len) { t, a, _ -> body(el(t), a) }
            accessor(elementProto, name, { t, _, _ -> if (isForm(el(t))) fn else Undefined }) { t, a, _ -> (t as JSObject).defineData(name, a.arg(0), PWEC); Undefined }
        }
        // submit() skips the submit event and validation; requestSubmit() is what a click on a submit button does
        formMethod("submit", 0) { e, _ -> host.submitForm(e, null); Undefined }
        formMethod("requestSubmit", 0) { e, a ->
            val sub = (a.arg(0) as? NodeObj)?.node as? Element
            if (sub != null && (Forms.formOf(sub) !== e || !(sub.isHtml("button") && (sub.getAttribute("type") ?: "submit").lowercase() == "submit" || sub.isHtml("input") && Forms.inputType(sub) in setOf("submit", "image"))))
                throw typeError("Failed to execute 'requestSubmit' on 'HTMLFormElement': The specified element is not a submit button.")
            if ((e.hasAttribute("novalidate") || sub?.hasAttribute("formnovalidate") == true || invalidControls(e).isEmpty()) && hub.submit(e, sub)) host.submitForm(e, sub)
            Undefined
        }
        formMethod("reset", 0) { e, _ -> if (hub.simple("reset", e, bubbles = true, cancelable = true)) { Forms.reset(e); e.document?.mutated(e) }; Undefined }
        formMethod("checkValidity", 0) { e, _ -> invalidControls(e).isEmpty() }
        formMethod("reportValidity", 0) { e, _ -> invalidControls(e).isEmpty() }
    }
}
