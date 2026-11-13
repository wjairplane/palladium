package app.palladium.engine.browser

import app.palladium.engine.dom.*
import app.palladium.engine.layout.UrlUtil
import java.net.URLEncoder

object Forms {
    fun formOf(e: Element): Element? {
        e.getAttribute("form")?.let { id -> e.document?.getElementById(id)?.let { if (it.isHtml("form")) return it } }
        var p = e.parent
        while (p != null) { if (p is Element && p.isHtml("form")) return p; p = p.parent }
        return null
    }

    fun inputType(e: Element) = (e.getAttribute("type") ?: "text").lowercase()

    fun value(e: Element): String = when {
        e.isHtml("textarea") -> e.formValue ?: e.textContent.removePrefix("\n")
        e.isHtml("select") -> selectedOptions(e).firstOrNull()?.let { optionValue(it) } ?: ""
        else -> e.formValue ?: e.getAttribute("value") ?: (if (inputType(e) in setOf("checkbox", "radio")) "on" else "")
    }

    fun isChecked(e: Element) = e.checked ?: e.hasAttribute("checked")

    fun options(sel: Element) = sel.descendants().filter { it.isHtml("option") }.toList()
    /** The <select> an <option> belongs to (through an <optgroup>), if any. */
    fun selectOf(o: Element): Element? { var p = o.parent; while (p is Element) { if (p.isHtml("select")) return p; p = p.parent }; return null }
    fun optionValue(o: Element) = o.getAttribute("value") ?: app.palladium.engine.css.Scan.collapseWs(o.textContent.trim())
    fun selectedOptions(sel: Element): List<Element> {
        val opts = options(sel)
        if (opts.isEmpty()) return emptyList()
        if (sel.hasAttribute("multiple")) return opts.filter { it.checked ?: it.hasAttribute("selected") }
        val idx = sel.selectedIndex ?: opts.indexOfFirst { it.hasAttribute("selected") }.let { if (it < 0) 0 else it }
        return listOfNotNull(opts.getOrNull(idx))
    }

    fun controls(form: Element): List<Element> {
        val doc = form.document
        val inside = form.descendants().filter { it.isHtml("input", "select", "textarea", "button") }.toList()
        val id = form.id
        val outside = if (id.isNotEmpty() && doc != null) (doc.documentElement?.descendants()?.filter { it.isHtml("input", "select", "textarea", "button") && it.getAttribute("form") == id }?.toList() ?: emptyList()) else emptyList()
        return (inside + outside).distinct()
    }

    /** Build the form data set (name, value) pairs. */
    fun dataSet(form: Element, submitter: Element?): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (c in controls(form)) {
            if (c.hasAttribute("disabled")) continue
            if (generateSequence(c.parent) { it.parent }.any { it is Element && it.isHtml("fieldset") && it.hasAttribute("disabled") }) continue
            val name = c.getAttribute("name") ?: continue
            if (name.isEmpty()) continue
            when {
                c.isHtml("button") -> { if (c === submitter && (c.getAttribute("type") ?: "submit").lowercase() == "submit") out.add(name to (c.getAttribute("value") ?: "")) }
                c.isHtml("select") -> for (o in selectedOptions(c)) out.add(name to optionValue(o))
                c.isHtml("textarea") -> out.add(name to value(c).replace("\r\n", "\n").replace("\n", "\r\n"))
                else -> when (inputType(c)) {
                    "submit", "button", "reset" -> if (c === submitter && inputType(c) == "submit") out.add(name to (c.getAttribute("value") ?: "Submit"))
                    "image" -> if (c === submitter) { out.add("$name.x" to "0"); out.add("$name.y" to "0") }
                    "checkbox", "radio" -> if (isChecked(c)) out.add(name to value(c))
                    "file" -> out.add(name to "")
                    else -> out.add(name to value(c))
                }
            }
        }
        return out
    }

    class Submission(val url: String, val method: String, val body: ByteArray?, val contentType: String?, val target: String?)

    fun submission(form: Element, submitter: Element?, baseUrl: String): Submission? {
        val action = submitter?.getAttribute("formaction") ?: form.getAttribute("action") ?: ""
        val method = (submitter?.getAttribute("formmethod") ?: form.getAttribute("method") ?: "get").lowercase()
        val enctype = (submitter?.getAttribute("formenctype") ?: form.getAttribute("enctype") ?: "application/x-www-form-urlencoded").lowercase()
        val target = submitter?.getAttribute("formtarget") ?: form.getAttribute("target")
        if (method == "dialog") return null
        val url = UrlUtil.resolve(baseUrl, action.ifEmpty { baseUrl })
        val data = dataSet(form, submitter)
        val charset = Charsets.UTF_8
        fun enc(s: String) = URLEncoder.encode(s, charset.name())
        val urlencoded = data.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        return if (method == "post") {
            if (enctype == "multipart/form-data") {
                val boundary = "----PalladiumFormBoundary" + System.nanoTime().toString(16)
                val sb = StringBuilder()
                for ((k, v) in data) sb.append("--$boundary\r\nContent-Disposition: form-data; name=\"${k.replace("\"", "%22")}\"\r\n\r\n$v\r\n")
                sb.append("--$boundary--\r\n")
                Submission(url, "POST", sb.toString().toByteArray(charset), "multipart/form-data; boundary=$boundary", target)
            } else if (enctype == "text/plain") Submission(url, "POST", data.joinToString("\r\n") { "${it.first}=${it.second}" }.toByteArray(charset), "text/plain", target)
            else Submission(url, "POST", urlencoded.toByteArray(charset), "application/x-www-form-urlencoded", target)
        } else {
            val base = url.substringBefore('#').substringBefore('?')
            Submission(if (urlencoded.isEmpty()) "$base?" else "$base?$urlencoded", "GET", null, null, target)
        }
    }

    /** Reset form controls to their default values. */
    fun reset(form: Element) {
        for (c in controls(form)) { c.formValue = null; c.checked = null; c.selectedIndex = null }
    }
}
