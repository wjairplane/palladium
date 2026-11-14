package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import kotlin.test.*

/** `<script type=module>` scripts that need no module graph: ordering, `nomodule`, the legacy fallback, MIME and CORS, errors; against a local server. */
@Timeout(60)
class ModuleScriptsTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    private val seen = java.util.Collections.synchronizedList(ArrayList<String>())   // "path origin=<Origin> cookie=<Cookie>" per request
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }

    /** Serves /<name>.js as `log.push('<name>')`, with [type] as its Content-Type, unless [routes] has the path ([body] to type); [extra] adds response headers. */
    private fun server(type: String = "text/javascript", extra: Map<String, String> = emptyMap(), routes: Map<String, Pair<String, String?>> = emptyMap()): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path
                seen.add("$path origin=${ex.requestHeaders.getFirst("Origin")} cookie=${ex.requestHeaders.getFirst("Cookie")}")
                val route = routes[path]
                val body = route?.first ?: if (path.endsWith(".js") && path != "/404.js") "log.push('${path.removePrefix("/").removeSuffix(".js")}')" else null
                if (body == null) ex.sendResponseHeaders(404, -1)
                else {
                    val b = body.toByteArray()
                    val t = if (route != null) route.second else type
                    if (t != null) ex.responseHeaders.add("Content-Type", t)
                    for ((k, v) in extra) ex.responseHeaders.add(k, v)
                    ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b)
                }
            } catch (e: Exception) {} finally { ex.close() }
        }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun page(base: String, body: String, live: Boolean = false, setup: (Page) -> Unit = {}): Page =
        Page(platform, HttpClient().also { it.cacheEnabled = false }).also { p ->
            pages.add(p); p.javascriptEnabled = true; p.liveScripts = live; setup(p)
            p.loadHtml("<head><title></title></head><body><script>var log = [];</script>$body</body>", "$base/index.html")
        }
    private fun title(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""
    private val finish = "<script>addEventListener('load', function () { document.title = log.join(',') })</script>"
    private fun summary() = logs.last { it.startsWith("scripts: ") && it.contains(" found") }
    private fun both(check: (live: Boolean) -> Unit) { for (live in listOf(false, true)) { logs.clear(); seen.clear(); check(live) } }

    @Test fun modulesAreDeferredInDocumentOrderWithDeferScriptsBeforeDomContentLoaded() = both { live ->
        val base = server()
        val p = page(base, "<script>log.push('c1')</script><script type=module src=/m1.js></script><script defer src=/d1.js></script>" +
            "<script type=module>log.push('mi')</script><script async type=module src=/ma.js></script><script src=/c2.js></script>" +
            "<script>document.addEventListener('DOMContentLoaded', function () { log.push('DCL') })</script>" + finish, live)
        // classic scripts (and async modules, like async classic ones) in document order, then the deferred ones, modules among them, in document order
        assertEquals("c1,ma,c2,m1,d1,mi,DCL", title(p), "live=$live")
        assertTrue(summary().startsWith("scripts: 9 found, 9 run (3 modules), 0 errors"), summary())
    }

    @Test fun scriptsInsertedByScriptRunAsyncLikeOtherInsertedScripts() = both { live ->
        val base = server()
        val p = page(base, "<script>(function () { var m = document.createElement('script'); m.type = 'module'; m.src = '/dm.js'; m.onload = function () { log.push('dm loaded') }; document.head.appendChild(m);" +
            "var c = document.createElement('script'); c.src = '/dc.js'; document.head.appendChild(c);" +
            "var i = document.createElement('script'); i.type = 'module'; i.text = 'log.push(\"inline dyn\")'; document.head.appendChild(i); log.push('inserted') })()</script>" +
            "<script type=module>log.push('static module')</script>" + finish, live)
        // the inserting script finishes first; an inserted inline module runs as its own step after it
        val t = title(p)
        assertTrue(t.startsWith("inserted,"), "live=$live: $t")
        assertEquals(setOf("inserted", "static module", "dm", "dm loaded", "dc", "inline dyn"), t.split(',').toSet(), "live=$live: $t")
        assertTrue(t.contains("dm,dm loaded"), t)
        // an inserted inline module runs right after the inserting script, before the deferred static module; downloads in insertion order
        if (!live) assertEquals("inserted,inline dyn,static module,dm,dm loaded,dc", t)
    }

    @Test fun moduleCodeIsStrictHasUndefinedThisAndItsOwnScopeWhileGlobalsAreShared() = both { live ->
        val base = server()
        val p = page(base, "<script>var classicVar = 'c'; let classicLet = 'l'</script>" +
            "<script type=module>var a = 'A'; let b = 'B'; function f() {} class K {}; var res = [this === undefined, (function () { return this })() === undefined, 'a' in window, 'f' in window, typeof b];" +
            "try { neverDeclared = 1 } catch (e) { res.push(e.name) } window.leakFree = typeof a; window.shared = 'set by module'; classicVar = 'changed'; res.push(classicLet); window.first = res.join('/')</script>" +
            "<script type=module>log.push(typeof a + typeof b + typeof f + typeof K + typeof res); var a = 'second'; window.second = a</script>" +
            "<script>addEventListener('load', function () { log.push(first, shared, classicVar, typeof a, typeof res, typeof neverDeclared, window.second) })</script>" + finish, live)
        assertEquals("undefinedundefinedundefinedundefinedundefined,true/true/false/false/string/ReferenceError/l,set by module,changed,undefined,undefined,undefined,second", title(p), "live=$live")
    }

    @Test fun moduleExportsAreTolerated() = both { live ->
        val p = page(server(), "<script type=module>export const answer = 42; export function twice(x) { return x * 2 } export default class {}; export { answer as other }; log.push('ran ' + twice(answer))</script>" + finish, live)
        assertEquals("ran 84", title(p))
        assertTrue(summary().contains("3 run (1 modules), 0 errors"), summary())
    }

    @Test fun importMetaUrlIsTheScriptsUrlOrTheDocumentsForInlineModules() = both { live ->
        val base = server()
        val p = page(base, "<script type=module src=/meta.js></script><script type=module>log.push('inline ' + import.meta.url)</script>" + finish, live)
        // /meta.js is served as log.push('meta'); read the url from a module that prints it
        assertEquals("meta,inline $base/index.html", title(p))
        val q = page(server(routes = mapOf("/m.js" to ("log.push(import.meta.url, typeof import.meta)" to "text/javascript"))), "<script type=module src=/m.js></script>" + finish, live)
        assertTrue(title(q).endsWith("/m.js,object"), title(q))
    }

    @Test fun aModuleUrlIsEvaluatedOncePerDocumentButEachScriptElementGetsLoad() = both { live ->
        val base = server()
        val p = page(base, "<script type=module src=/once.js onload=\"log.push('load1')\"></script><script type=module src=/once.js onload=\"log.push('load2')\"></script>" +
            "<script type=module src=\"/once.js#frag\"></script><script type=module>log.push('inline a')</script><script type=module>log.push('inline a')</script>" + finish, live)
        // the module map is keyed by the whole URL: with another fragment it is another module (as in browsers); inline modules are never shared
        assertEquals("once,load1,load2,once,inline a,inline a", title(p), "live=$live")
    }

    @Test fun currentScriptIsNullWhileAModuleRuns() = both { live ->
        val p = page(server(), "<script id=c>log.push(document.currentScript && document.currentScript.id)</script><script type=module>log.push(String(document.currentScript))</script>" + finish, live)
        assertEquals("c,null", title(p))
    }

    @Test fun nomodulePageScriptsDoNotRunWhenModulesRun() = both { live ->
        val base = server()
        val p = page(base, "<script type=module src=/m1.js></script><script nomodule src=/n1.js></script><script nomodule>log.push('inline nomodule')</script>" + finish, live)
        assertEquals("m1", title(p), "live=$live")
        assertTrue(summary().contains("2 skipped (nomodule)"), summary())
        assertTrue(seen.none { it.startsWith("/n1.js") }, "a nomodule script next to running modules is not even downloaded: $seen")
    }

    @Test fun aModuleThatNeedsImportsIsSkippedAndTheDocumentFallsBackToNomodule() = both { live ->
        val base = server(routes = mapOf("/imp.js" to ("import x from './x.js'; log.push('never')" to "text/javascript"), "/reexp.js" to ("export * from './x.js'" to "text/javascript"), "/tla.js" to ("await 1; log.push('never')" to "text/javascript")))
        val p = page(base, "<script type=module src=/imp.js></script><script type=module src=/m1.js></script><script type=module src=/reexp.js></script><script type=module src=/tla.js></script>" +
            "<script type=module>import './nothing.js'</script><script nomodule src=/n1.js></script><script nomodule>log.push('inline nomodule')</script>" + finish, live)
        // legacy fallback: the runnable module m1 is skipped too, the nomodule scripts run in order
        assertEquals("n1,inline nomodule", title(p), "live=$live")
        assertTrue(logs.contains("js: module skipped (static import): $base/imp.js"), logs.toString())
        assertTrue(logs.contains("js: module skipped (re-export): $base/reexp.js"), logs.toString())
        assertTrue(logs.contains("js: module skipped (top-level await): $base/tla.js"), logs.toString())
        assertTrue(logs.contains("js: module skipped (static import): inline-module#1"), logs.toString())
        assertTrue(logs.contains("js: module skipped (legacy fallback): $base/m1.js"), logs.toString())
        assertTrue(summary().contains("4 skipped (module imports)") && summary().contains("1 skipped (module fallback)"), summary())
    }

    @Test fun withoutNomodulePagesRunTheRunnableModulesAndSkipOnlyTheOthers() = both { live ->
        val base = server(routes = mapOf("/imp.js" to ("import x from './x.js'" to "text/javascript")))
        val p = page(base, "<script type=module src=/imp.js></script><script type=module src=/m1.js></script>" + finish, live)
        assertEquals("m1", title(p), "live=$live")
        assertTrue(summary().contains("1 skipped (module imports)") && !summary().contains("fallback"), summary())
    }

    @Test fun aModuleThatFailsToFetchOrParseDoesNotMakeTheDocumentLegacy() = both { live ->
        val base = server(routes = mapOf("/bad.js" to ("let x = ;" to "text/javascript")))
        val p = page(base, "<script type=module src=/404.js onerror=\"log.push('error event')\"></script><script type=module src=/bad.js></script><script type=module src=/m1.js></script><script nomodule src=/n1.js></script>" + finish, live)
        assertEquals("error event,m1", title(p), "live=$live")
    }

    @Test fun moduleScriptsMustBeServedAsJavaScript() = both { live ->
        val base = server(routes = mapOf("/plain.js" to ("log.push('plain')" to "text/plain"), "/html.js" to ("log.push('html')" to "text/html; charset=utf-8"), "/none.js" to ("log.push('none')" to null), "/ok.js" to ("log.push('ok')" to "application/javascript; charset=utf-8")))
        val p = page(base, "<script type=module src=/plain.js onerror=\"log.push('plain refused')\" onload=\"log.push('plain loaded')\"></script><script type=module src=/html.js onerror=\"log.push('html refused')\"></script>" +
            "<script type=module src=/none.js onerror=\"log.push('none refused')\"></script><script type=module src=/ok.js></script><script src=/plain.js></script>" + finish, live)
        // a classic script may be text/plain (as in browsers); a module may not, and gets `error`
        assertEquals("plain,plain refused,html refused,none refused,ok", title(p), "live=$live")
        assertTrue(logs.any { it.startsWith("js: fetch failed $base/plain.js: disallowed MIME type \"text/plain\"") }, logs.toString())
    }

    /** Browsers refuse a script served as image, audio, video or CSV (a tracking pixel loaded through a script tag): `error`, nothing runs, no SyntaxError. */
    @Test fun aClassicScriptServedAsAnImageIsRefused() = both { live ->
        val base = server(routes = mapOf("/pixel.js" to ("GIF89a" to "image/gif"), "/data.js" to ("log.push('csv')" to "text/csv")))
        val p = page(base, "<script src=/pixel.js onerror=\"log.push('pixel refused')\"></script><script src=/data.js onerror=\"log.push('csv refused')\"></script><script src=/m1.js></script>" +
            "<script>log.push(navigator.plugins.length + ':' + navigator.mimeTypes.length + ':' + navigator.javaEnabled())</script>" + finish, live)
        assertEquals("pixel refused,csv refused,m1,0:0:false", title(p), "live=$live")
        assertTrue(summary().contains("0 errors"), summary())
    }

    @Test fun crossOriginModulesNeedCorsAndSendNoCookiesUnlessCrossoriginUseCredentials() = both { live ->
        val other = server(extra = mapOf("Access-Control-Allow-Origin" to "*"))
        val denied = server()
        val credentialed = server(extra = mapOf("Access-Control-Allow-Origin" to "http://other.example", "Access-Control-Allow-Credentials" to "true"))
        val base = server()
        val origin = base
        val named = server(extra = mapOf("Access-Control-Allow-Origin" to origin, "Access-Control-Allow-Credentials" to "true"))
        val p = page(base, "<script type=module src=$other/cors.js></script><script type=module src=$denied/nocors.js onerror=\"log.push('blocked')\"></script>" +
            "<script type=module src=$credentialed/wrongorigin.js onerror=\"log.push('wrong origin')\" crossorigin=use-credentials></script>" +
            "<script type=module src=$named/named.js crossorigin=use-credentials></script><script type=module src=$named/named2.js crossorigin></script><script type=module src=/same.js></script>" +
            "<script src=$denied/classic.js></script>" + finish, live) { it.http.cookies.set("$other/", "sid=other") }
        assertEquals("classic,cors,blocked,wrong origin,named,named2,same", title(p), "live=$live")
        assertTrue(seen.any { it.startsWith("/cors.js origin=$origin cookie=null") }, "cross-origin module: Origin sent, no cookie: $seen")
        // cookies are per host, not per port: the one set above would go to every server if credentials were sent
        assertTrue(seen.any { it.startsWith("/named.js origin=$origin cookie=sid=other") }, "crossorigin=use-credentials sends cookies: $seen")
        assertTrue(seen.any { it.startsWith("/named2.js origin=$origin cookie=null") }, "crossorigin (anonymous) sends none: $seen")
        assertTrue(seen.any { it.startsWith("/same.js origin=null cookie=sid=other") }, "a same-origin module sends them: $seen")
        assertTrue(seen.any { it.startsWith("/classic.js origin=null") }, "a classic script is no-cors: $seen")
        assertTrue(seen.any { it.startsWith("/same.js origin=null") }, "same-origin module GET carries no Origin: $seen")
        assertTrue(logs.any { it.startsWith("js: fetch failed $denied/nocors.js: blocked by CORS policy") }, logs.toString())
    }

    @Test fun aThrowingModuleIsReportedAndLaterScriptsStillRun() = both { live ->
        val base = server(routes = mapOf("/throws.js" to ("log.push('before'); null.x; log.push('after')" to "text/javascript"), "/syntax.js" to ("let x = ;" to "text/javascript")))
        val p = page(base, "<script>window.onerror = function (m, src, line, col) { log.push('onerror:' + (src.indexOf('throws.js') > 0 || src.indexOf('syntax.js') > 0 || src.indexOf('inline') >= 0) + ':' + line) }</script>" +
            "<script type=module src=/throws.js onload=\"log.push('load throws')\" onerror=\"log.push('error throws')\"></script><script type=module src=/syntax.js onload=\"log.push('load syntax')\"></script>" +
            "<script type=module>throw new Error('inline boom')</script><script type=module>log.push('still runs')</script>" + finish, live)
        val t = title(p)
        // an exception or a syntax error is an error report (window.onerror) and then `load`, never `error`: that is for a failed fetch only
        assertEquals("before,onerror:true:1,load throws,onerror:true:1,load syntax,onerror:true:1,still runs", t, "live=$live")
        assertTrue(logs.any { it.startsWith("js error: TypeError: Cannot read properties of null") && it.contains("$base/throws.js:1:") }, logs.toString())
        assertTrue(logs.any { it.startsWith("js error: Error: inline boom") }, logs.toString())
        assertTrue(logs.any { it.startsWith("js error: SyntaxError") }, logs.toString())
        assertTrue(summary().contains("3 errors"), summary())
    }

    @Test fun aLoopingModuleIsStoppedByTheBudgetAndTheLoadGoesOn() {
        val base = server(routes = mapOf("/loop.js" to ("while (true) {}" to "text/javascript")))
        val p = page(base, "<script type=module src=/loop.js></script><script type=module>log.push('after loop')</script>" + finish) { it.scriptBudgetMs = 300 }
        assertEquals("after loop", title(p))
        assertTrue(summary().contains("1 stopped by the time budget"), summary())
    }

    @Test fun dynamicImportRejectsWithATypeErrorAndLogsOneLine() = both { live ->
        val p = page(server(), "<script type=module>import('./a.js').catch(function (e) { log.push(e.name + ': ' + e.message) }); import('./b.js').catch(function () { log.push('b') })</script>" + finish, live)
        assertEquals("TypeError: dynamic import is not supported,b", title(p))
        assertEquals(1, logs.count { it.startsWith("js: import() is not supported yet") }, logs.toString())
    }

    @Test fun domContentLoadedWaitsForModulesAndLoadForAsyncOnes() = both { live ->
        val p = page(server(), "<script type=module src=/m1.js></script><script>document.addEventListener('DOMContentLoaded', function () { log.push('DCL:' + log.join('+')) })</script>" + finish, live)
        assertEquals("m1,DCL:m1", title(p))
    }
}
