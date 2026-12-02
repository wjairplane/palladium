package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*

/** Runs a script in a real page's script realm (all Web APIs installed) and returns what it `print()`ed, line by line. */
object PageRun {
    val logs = ArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { synchronized(logs) { logs.add(msg) } }
    }

    fun page(html: String, url: String = "https://example.test/"): Page = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.loadHtml(html, url) }

    /** [script] runs as a classic script at the end of the body (after [body]); `print(x)` collects a line (also from promise callbacks that settle within a dozen microtask turns). Errors thrown by the script become a line starting with `Uncaught`. */
    fun lines(script: String, body: String = "", url: String = "https://example.test/", hops: Int = 12): List<String> {
        val src = "var __o = []; function print(s) { __o.push(String(s)); }\ntry {\n$script\n} catch (e) { __o.push('Uncaught ' + (e && e.stack || e)); }\nvar __hops = $hops; (function done() { if (--__hops > 0) Promise.resolve().then(done); else document.documentElement.setAttribute('data-out', __o.join('\\n')); })();"
        val p = page("<!doctype html><html><head></head><body>$body<script>$src</script></body></html>", url)
        val out = p.doc.documentElement!!.getAttribute("data-out") ?: return listOf("(script did not finish) " + synchronized(logs) { logs.takeLast(5) })
        return if (out.isEmpty()) emptyList() else out.split('\n')
    }
}
