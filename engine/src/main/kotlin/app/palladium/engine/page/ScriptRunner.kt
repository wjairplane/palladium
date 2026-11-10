package app.palladium.engine.page

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import app.palladium.engine.js.dom.NetApis
import app.palladium.engine.js.dom.WebApis
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.Charsets
import app.palladium.engine.net.Request
import java.util.PriorityQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs a page's classic `<script>`s (inline and external) in document order against its DOM, then drains
 * timers on a virtual clock. Everything happens on one dedicated thread with a large stack.
 * Still missing: events, modules, document.write, real-time timers, fetch/XHR.
 */
class ScriptRunner(private val page: Page) {
    private class Timer(val id: Int, val at: Long, val seq: Long, val fn: Any?, val args: Array<Any?>, val interval: Long?) { var runs = 0 }

    private val SCRIPT_BUDGET_MS get() = page.scriptBudgetMs
    private val CALLBACK_BUDGET_MS get() = maxOf(page.scriptBudgetMs / 2, 1L)
    private val jsTypes = setOf("", "text/javascript", "application/javascript", "application/x-javascript", "text/ecmascript", "application/ecmascript")
    private val timers = PriorityQueue<Timer>(compareBy<Timer>({ it.at }, { it.seq }))
    private val cancelled = HashSet<Int>()
    private var nextId = 1
    private var seq = 0L
    private var now = 0L

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(null, r, "palladium-js", 64L * 1024 * 1024).also { it.isDaemon = true } }
    private var realm: Realm? = null
    private var host: DomBindings.Host? = null
    /** Layout geometry, page environment and scroll/resize delivery for this page's scripts (see PageLayout). */
    val layoutBridge = PageLayout(page) { runEvent(it) }

    /** Run [task] on the script thread like an event callback (callback budget, then microtasks and timers); does not wait for it. */
    fun runEvent(task: () -> Unit) {
        try {
            executor.execute {
                val r = realm ?: return@execute
                val prev = Realm.enter(r)
                r.setBudget(CALLBACK_BUDGET_MS)
                try { task(); r.runMicrotasks(); drainTimers(r) }
                catch (e: JSException) { r.reportError(e.value) }
                catch (e: ScriptTerminated) { page.platform.log("js: event: ${e.message}") }
                catch (e: Throwable) { page.platform.log("js: event: $e") }
                finally { r.clearBudget(); Realm.leave(prev) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {}
    }

    /** Run the page's scripts, fire DOMContentLoaded/load, then drain timers. Gives up waiting after [timeoutMs]. */
    fun run(timeoutMs: Long = 15000) {
        val root = page.doc.documentElement ?: return
        val scripts = (sequenceOf(root) + root.descendants()).filter { it.isHtml("script") && runnable(it) }.toList()
        if (scripts.isEmpty()) { executor.shutdown(); return }
        submit(timeoutMs) { runAll(scripts) }
    }

    private fun <T> submit(timeoutMs: Long, task: () -> T): T? {
        val f = try { executor.submit<T> { try { task() } catch (e: Throwable) { page.platform.log("js: $e"); throw e } } }
            catch (e: Throwable) { page.platform.log("js: could not start script thread: $e"); return null }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) { page.platform.log("js: still running after ${timeoutMs}ms, continuing without waiting"); null }
        catch (e: Exception) { null }
    }

    fun shutdown() { realm?.interrupted = true; executor.shutdownNow() }

    /** Dispatch a click at [node] (or its nearest element). Returns true if a listener called preventDefault. */
    fun dispatchClick(node: Node?, timeoutMs: Long = 5000): Boolean {
        val r = realm ?: return false
        val h = host ?: return false
        var n = node; while (n != null && n !is Element) n = n.parent
        val target = (n ?: return false)
        return submit(timeoutMs) {
            val prev = Realm.enter(r)
            r.setBudget(CALLBACK_BUDGET_MS)
            try {
                val ev = h.hub.create("click", bubbles = true, cancelable = true, kind = "MouseEvent")
                val ok = h.hub.dispatch(h.wrap(target) as JSObject, ev)
                r.runMicrotasks(); drainTimers(r)
                !ok
            } catch (e: ScriptTerminated) { page.platform.log("js: click handler: ${e.message}"); false } finally { r.clearBudget(); Realm.leave(prev) }
        } ?: false
    }

    private fun runnable(e: Element): Boolean {
        if (e.hasAttribute("nomodule")) return false
        val type = (e.getAttribute("type") ?: "").substringBefore(';').trim().lowercase()
        val lang = (e.getAttribute("language") ?: "").lowercase()
        return type in jsTypes && (lang.isEmpty() || lang.startsWith("javascript"))
    }

    private fun runAll(scripts: List<Element>) {
        val r = Realm()
        r.errorReporter = { page.platform.log("js error: " + JsShell.inspect(it, 0)) }
        JsShell.installConsole(r) { page.platform.log("console: $it") }
        val h = DomBindings.install(r, page.doc, layoutBridge)
        realm = r; host = h
        WebApis.install(r, page.doc, h, page.deviceWidth, page.deviceHeight)
        NetApis.install(r, page.doc, h, page.http, page.referrer)
        installWindow(r)
        for (s in scripts) {
            val src = s.getAttribute("src")
            val (code, name) = if (src != null && src.isNotBlank()) fetch(UrlUtil.resolve(page.doc.url, src.trim())) ?: continue else s.textContent to "inline"
            h.currentScript = s
            r.setBudget(SCRIPT_BUDGET_MS)
            try { r.runScript(code, name) } catch (e: ScriptTerminated) { page.platform.log("js: $name: ${e.message}") } finally { h.currentScript = null; r.clearBudget() }
        }
        fire(r, h, "DOMContentLoaded", target = h.wrap(page.doc) as JSObject, state = "interactive")
        fire(r, h, "load", target = r.global, state = "complete")
        drainTimers(r)
    }

    private fun fire(r: Realm, h: DomBindings.Host, type: String, target: JSObject, state: String) {
        h.readyState = state
        try { h.hub.dispatch(target, h.hub.create(type, bubbles = type == "DOMContentLoaded", cancelable = false)) } catch (e: JSException) { r.reportError(e.value) }
        r.runMicrotasks()
    }

    private fun fetch(abs: String): Pair<String, String>? = try {
        val resp = page.http.fetch(Request(abs, headers = mapOf("Accept" to "*/*"), referrer = page.url))
        if (resp.ok) Charsets.decode(resp.body, resp.contentType.ifEmpty { "text/javascript" }) to abs else { page.platform.log("js fetch $abs: HTTP ${resp.status}"); null }
    } catch (e: Exception) { page.platform.log("js fetch $abs: $e"); null }

    private fun installWindow(r: Realm) = with(r) {
        fun add(repeat: Boolean) = { _: Any?, a: Array<Any?>, _2: Any? ->
            val fn = a.arg(0)
            val delay = maxOf(0L, JS.toNumber(a.arg(1)).let { if (it.isNaN()) 0.0 else it }.toLong())
            val id = nextId++
            timers.add(Timer(id, now + delay, seq++, fn, if (a.size > 2) a.copyOfRange(2, a.size) else emptyArray(), if (repeat) maxOf(delay, 1L) else null))
            id.toDouble()
        }
        method(global, "setTimeout", 2, add(false))
        method(global, "setInterval", 2, add(true))
        method(global, "requestAnimationFrame", 1) { _, a, _ ->
            val id = nextId++
            timers.add(Timer(id, now + 16, seq++, a.arg(0), arrayOf(now + 16.0), null))
            id.toDouble()
        }
        method(global, "cancelAnimationFrame", 1) { _, a, _ -> if (a.arg(0) is Double) cancelled.add(JS.toNumber(a.arg(0)).toInt()); Undefined }
        for (n in listOf("clearTimeout", "clearInterval")) method(global, n, 1) { _, a, _ -> if (a.arg(0) is Double) cancelled.add(JS.toNumber(a.arg(0)).toInt()); Undefined }

        val loc = JSObject(objectProto)
        val u = try { java.net.URI(page.doc.url) } catch (e: Exception) { null }
        loc.defineData("href", page.doc.url, PWEC)
        loc.defineData("protocol", (u?.scheme ?: "about") + ":", PWEC)
        loc.defineData("host", u?.authority ?: "", PWEC)
        loc.defineData("hostname", u?.host ?: "", PWEC)
        loc.defineData("pathname", u?.rawPath?.ifEmpty { "/" } ?: "", PWEC)
        loc.defineData("search", u?.rawQuery?.let { "?$it" } ?: "", PWEC)
        loc.defineData("hash", u?.rawFragment?.let { "#$it" } ?: "", PWEC)
        loc.defineData("origin", if (u?.host != null) "${u.scheme}://${u.authority}" else "null", PWEC)
        global.defineData("location", loc, PWC)
        (global.get("document", global) as? JSObject)?.defineData("location", loc, PWC)
        val nav = JSObject(objectProto)
        nav.defineData("userAgent", page.http.userAgent, PWEC)
        nav.defineData("language", "en-US", PWEC)
        nav.defineData("languages", newArray(listOf("en-US", "en")), PWEC)
        nav.defineData("platform", "Linux", PWEC)
        nav.defineData("cookieEnabled", false, PWEC)
        global.defineData("navigator", nav, PWC)
    }

    /** Run pending timers in order on a virtual clock (no real waiting), bounded so runaway loops end. */
    private fun drainTimers(r: Realm) {
        var ran = 0
        val deadline = now + 3000
        while (true) {
            val t = timers.poll() ?: break
            if (t.at > deadline || ran >= 500) { timers.add(t); break }
            if (t.id in cancelled) continue
            now = maxOf(now, t.at); ran++; t.runs++
            r.setBudget(CALLBACK_BUDGET_MS)
            if (JS.isCallable(t.fn)) try { r.call(t.fn, Undefined, t.args) } catch (e: JSException) { r.reportError(e.value) } catch (e: ScriptTerminated) { page.platform.log("js: timer: ${e.message}") }
            r.clearBudget()
            r.runMicrotasks()
            if (t.interval != null && t.runs < 20 && t.id !in cancelled) timers.add(Timer(t.id, now + t.interval, seq++, t.fn, t.args, t.interval).also { it.runs = t.runs })
        }
    }
}
