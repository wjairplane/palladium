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

    private val js = "text/javascript"
    private fun routes(vararg r: Pair<String, String>) = r.associate { it.first to (it.second to js as String?) }

    @Test fun aModuleGraphRunsInDependencyOrderEachFileOnce() = both { live ->
        val base = server(routes = routes(
            "/main.js" to "import { a } from './a.js'; import { b } from './lib/b.js'; import './a.js'; log.push('main ' + a + b)",
            "/a.js" to "import { shared } from './lib/shared.js'; log.push('a'); export const a = 'A' + shared",
            "/lib/b.js" to "import { shared } from './shared.js'; import { a } from '../a.js'; log.push('b'); export const b = 'B' + shared + a",
            "/lib/shared.js" to "log.push('shared'); export const shared = 'S'"))
        val p = page(base, "<script type=module src=/main.js></script><script type=module>import { a } from './a.js'; log.push('inline ' + a)</script>" + finish, live)
        assertEquals("shared,a,b,main ASBSAS,inline AS", title(p), "live=$live")
        assertEquals(1, seen.count { it.startsWith("/a.js") } + 0, "one fetch per URL: $seen")
        assertTrue(summary().contains("2 run (2 modules)") || summary().contains("(2 modules)"), summary())
        assertTrue(summary().contains("4 module files"), summary())
    }

    @Test fun importedBindingsAreLiveAcrossFilesAndCycles() = both { live ->
        val base = server(routes = routes(
            "/main.js" to "import { n, bump } from './c.js'; import * as ns from './c.js'; log.push(n); bump(); log.push(n + ':' + ns.n); import './x.js'",
            "/c.js" to "export let n = 0; export function bump() { n++ }",
            "/x.js" to "import { y, readX } from './y.js'; log.push('x ' + typeof readX + y); export const x = 'X'",
            "/y.js" to "import { x } from './x.js'; export const y = 'Y'; export function readX() { return x }; try { x } catch (e) { log.push(e.name) }"))
        val p = page(base, "<script type=module src=/main.js></script>" + finish, live)
        assertEquals("ReferenceError,x functionY,0,1:1", title(p), "live=$live")
    }

    @Test fun modulesRunAfterClassicScriptsAndWithDeferScriptsInDocumentOrder() = both { live ->
        val base = server(routes = routes(
            "/m1.js" to "import './dep.js'; log.push('m1')", "/dep.js" to "log.push('dep')",
            "/ma.js" to "import './dep2.js'; log.push('ma')", "/dep2.js" to "log.push('dep2')", "/d1.js" to "log.push('d1')", "/c2.js" to "log.push('c2')"))
        val p = page(base, "<script>log.push('c1')</script><script type=module src=/m1.js></script><script defer src=/d1.js></script>" +
            "<script type=module>import './dep.js'; log.push('mi')</script><script async type=module src=/ma.js></script><script src=/c2.js></script>" +
            "<script>document.addEventListener('DOMContentLoaded', function () { log.push('DCL') })</script>" + finish, live)
        assertEquals("c1,dep2,ma,c2,dep,m1,d1,mi,DCL", title(p), "live=$live")
    }

    @Test fun aFailedDependencyFailsThatModuleScriptOnlyAndTheLogSaysWhy() = both { live ->
        val base = server(routes = routes(
            "/missing.js" to "import './404.js'; log.push('never')", "/syn.js" to "import './bad.js'; log.push('never')", "/bad.js" to "let x = ;",
            "/bare.js" to "import 'lodash'; log.push('never')", "/ok.js" to "log.push('ok')"))
        val p = page(base, "<script type=module src=/missing.js onerror=\"log.push('e1')\"></script><script type=module src=/syn.js onerror=\"log.push('e2')\"></script>" +
            "<script type=module src=/bare.js onerror=\"log.push('e3')\"></script><script type=module src=/ok.js></script>" + finish, live)
        assertEquals("e1,e2,e3,ok", title(p), "live=$live")
        assertTrue(logs.any { it.startsWith("js: fetch failed $base/404.js") }, logs.toString())
        assertTrue(logs.any { it.startsWith("js error: SyntaxError") && it.contains("$base/bad.js") }, logs.toString())
        assertTrue(logs.any { it.startsWith("js: module failed") && it.contains("lodash") }, logs.toString())
        assertTrue(summary().contains("3 modules failed"), summary())
    }

    @Test fun aMissingExportIsASyntaxErrorAtLinkTimeAndNothingOfTheGraphRuns() = both { live ->
        val base = server(routes = routes("/m.js" to "import { nope } from './lib.js'; log.push('never')", "/lib.js" to "log.push('lib ran'); export const yes = 1"))
        val p = page(base, "<script>window.onerror = function (m) { log.push(String(m).slice(0, 60)) }</script><script type=module src=/m.js></script>" + finish, live)
        assertEquals("Uncaught SyntaxError: The requested module './lib.js' does n", title(p), "live=$live")
    }

    @Test fun importMapsResolveBareSpecifiersAndScopes() = both { live ->
        val base = server(routes = routes(
            "/m.js" to "import { v } from 'lib'; import { w } from 'pkg/deep.js'; import { s } from './scoped/user.js'; log.push(v + w + s)",
            "/real/lib.js" to "export const v = 'L'", "/pkg-dir/deep.js" to "export const w = 'W'",
            "/scoped/user.js" to "import { t } from 'lib'; export const s = t", "/scoped-lib.js" to "export const t = 'T'"))
        val p = page(base, "<script type=importmap>{\"imports\": {\"lib\": \"/real/lib.js\", \"pkg/\": \"/pkg-dir/\"}, \"scopes\": {\"/scoped/\": {\"lib\": \"/scoped-lib.js\"}}}</script>" +
            "<script type=module src=/m.js></script>" + finish, live)
        assertEquals("LWT", title(p), "live=$live")
    }

    @Test fun dynamicImportResolvesAgainstTheCallingScriptAndReturnsTheSameInstance() = both { live ->
        val base = server(routes = routes(
            "/sub/m.js" to "log.push('sub m ran'); export const v = 'subv'; export function load(n) { return import(n) }",
            "/sub/other.js" to "export default 'other'", "/other.js" to "export default 'root other'",
            "/boom.js" to "throw new Error('boom')", "/inc.js" to "window.count = (window.count || 0) + 1; export default window.count"))
        val p = page(base, "<script>import('/sub/m.js').then(function (m) { log.push('classic ' + m.v); return m.load('./other.js') }).then(function (o) { log.push(o.default) });" +
            "import('/inc.js'); import('/inc.js').then(function (m) { log.push('inc' + m.default) }); import('/boom.js').catch(function (e) { log.push('boom ' + e.message) }); import('/404.js').catch(function (e) { log.push(e.name) })</script>" +
            "<script type=module>const m = await import('/sub/m.js'); log.push('module ' + (m === (await import('/sub/m.js'))))</script>" + finish, live)
        val parts = title(p).split(',').toSet()
        assertEquals(setOf("classic subv", "sub m ran", "other", "inc1", "boom boom", "TypeError", "module true"), parts, "live=$live: ${title(p)} $logs")
    }

    @Test fun topLevelAwaitHoldsBackItsDependentsButNotTheOtherScripts() = both { live ->
        val base = server(routes = routes(
            "/slow.js" to "log.push('slow start'); await Promise.resolve(); await null; log.push('slow end'); export const s = 'S'",
            "/dep.js" to "import { s } from './slow.js'; log.push('dep ' + s)", "/sibling.js" to "log.push('sibling')"))
        val p = page(base, "<script type=module src=/dep.js></script><script type=module src=/sibling.js></script>" + finish, live)
        // awaits on resolved promises finish in the microtask checkpoint after the script, before the next script runs
        assertEquals("slow start,slow end,dep S,sibling", title(p), "live=$live")
    }

    @Test fun modulepreloadPrefetchesTheGraph() = both { live ->
        val base = server(routes = routes("/pre.js" to "import './pre2.js'; log.push('pre')", "/pre2.js" to "log.push('pre2')"))
        val p = page(base, "<link rel=modulepreload href=/pre.js><script type=module src=/pre.js></script>" + finish, live)
        assertEquals("pre2,pre", title(p))
        assertEquals(1, seen.count { it.startsWith("/pre.js") }, seen.toString())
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

    @Test fun domContentLoadedWaitsForModulesAndLoadForAsyncOnes() = both { live ->
        val p = page(server(), "<script type=module src=/m1.js></script><script>document.addEventListener('DOMContentLoaded', function () { log.push('DCL:' + log.join('+')) })</script>" + finish, live)
        assertEquals("m1,DCL:m1", title(p))
    }
}
