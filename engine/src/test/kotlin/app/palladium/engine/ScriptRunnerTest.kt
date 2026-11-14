package app.palladium.engine

import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.layout.*
import kotlin.test.*

class ScriptRunnerTest {
    private val logs = ArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private fun page(html: String, js: Boolean = true) = Page(platform, HttpClient()).also { it.javascriptEnabled = js; it.loadHtml(html, "https://example.test/a/b?q=1#h") }

    @Test fun scriptsChangeTheDom() {
        val p = page("<body><p id=a>old</p><script>document.getElementById('a').textContent = 'new ' + location.pathname + location.search;</script><script type='module'>document.body.setAttribute('data-x','yes')</script><script type='module'>import x from './x.js'; document.body.setAttribute('data-y','no')</script></body>")
        assertEquals("new /a/b?q=1", p.doc.getElementById("a")!!.textContent)
        assertEquals("yes", p.doc.body!!.getAttribute("data-x"))   // a module that needs no other module runs
        assertNull(p.doc.body!!.getAttribute("data-y"))   // one that imports is skipped (see ModuleScriptsTest)
    }

    /** `new URL` takes what browsers take: brackets in paths and queries (Next.js's `/[[...slug]]` routes), spaces, quotes; IPv6 hosts keep theirs. */
    @Test fun urlConstructorAcceptsBracketsAndSpaces() {
        val p = page("<body><script>" + """
            var u = new URL('/[[...markdownPath]]?markdownPath=learn', 'https://react.dev');
            console.log(u.origin, u.search, u.pathname.indexOf('markdownPath') > 0, u.href.startsWith('https://react.dev/'));
            console.log(new URL('https://x.test/a b/[1]?q=[x]#f g').host, new URL('http://[::1]:8080/p').host, new URL('http://[::1]:8080/p').port);
            try { new URL('nope') } catch (e) { console.log(e.name) }
        """.replace("console.log(", "log.push(").let { "var log = [];$it;document.title = log.join('|')" } + "</script></body>")
        assertEquals("https://react.dev|?markdownPath=learn|true|true|x.test|[::1]:8080|8080|TypeError", p.title)
    }

    /** Dot segments in an absolute URL are resolved, as every browser does (a webpack public path like `.../commercial/abc/../../commercial/def/chunk.js` is a 403 otherwise). */
    @Test fun absoluteUrlsLoseTheirDotSegments() {
        val p = page("<body><a id=a href='https://h.test/x/y/../../z/./w?q=../a#f'>l</a><script>document.title = [document.getElementById('a').href, new URL('http://h.test/a/b/../../../c').pathname].join('|')</script></body>")
        assertEquals("https://h.test/z/w?q=../a#f|/c", p.title)
    }

    @Test fun timersRunInOrderAndTitleReflectsScripts() {
        val p = page("<head><title>t</title></head><body><script>var out=[]; setTimeout(()=>{out.push('b'); document.title='done:'+out.join('')},20); setTimeout(()=>out.push('a'),10); var n=0; var h=setInterval(()=>{ if(++n==2) clearInterval(h) },5); console.log('hi')</script></body>")
        assertEquals("done:ab", p.title)
        assertTrue(logs.contains("console: hi"))
    }

    @Test fun cryptoGivesRandomValuesAndUuids() {
        val p = page("<body><script>var u = new Uint8Array(16); var same = crypto.getRandomValues(u) === u; var z = true; for (var i = 0; i < 16; i++) if (u[i]) z = false; document.body.setAttribute('r', same + ',' + z + ',' + /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(crypto.randomUUID()))</script></body>")
        assertEquals("true,false,true", p.doc.body!!.getAttribute("r"))
    }

    @Test fun errorsAreLoggedAndLaterScriptsStillRun() {
        val p = page("<body><script>nope.x</script><script>document.body.setAttribute('ok','1')</script></body>")
        assertEquals("1", p.doc.body!!.getAttribute("ok"))
        assertTrue(logs.any { it.startsWith("js error:") })
    }

    @Test fun disabledByDefault() {
        val p = page("<body><script>document.body.setAttribute('ran','1')</script></body>", js = false)
        assertNull(p.doc.body!!.getAttribute("ran"))
    }

    @Test fun lifecycleEventsAndReadyState() {
        val p = page("<body><script>var log=[]; log.push(document.readyState);" +
            "document.addEventListener('DOMContentLoaded',()=>log.push('dcl:'+document.readyState));" +
            "window.addEventListener('load',()=>{log.push('load:'+document.readyState); document.title=log.join(',')});</script></body>")
        assertEquals("loading,dcl:interactive,load:complete", p.title)
    }

    private fun titleOf(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""

    @Test fun clickCapturesBubblesAndCanBePrevented() {
        val p = page("<body><div id=o><button id=b>x</button></div><script>var log=[];" +
            "var o=document.getElementById('o'), b=document.getElementById('b');" +
            "o.addEventListener('click',()=>log.push('o-cap'),true);" +
            "o.addEventListener('click',e=>log.push('o-bub:'+e.target.id+':'+e.currentTarget.id));" +
            "b.addEventListener('click',e=>{log.push('b'); e.preventDefault()});" +
            "window.addEventListener('click',()=>document.title=log.join(','));</script></body>")
        assertTrue(p.dispatchClick(p.doc.getElementById("b")!!))
        assertEquals("o-cap,b,o-bub:b:o", titleOf(p))
        assertFalse(p.dispatchClick(p.doc.getElementById("o")!!))
    }

    @Test fun onceOnHandlersAndCustomEvents() {
        val p = page("<body><p id=x></p><script>var log=[]; var x=document.getElementById('x');" +
            "x.addEventListener('click',()=>log.push('1'),{once:true}); x.onclick=()=>log.push('on');" +
            "x.addEventListener('custom',e=>log.push('d'+e.detail)); x.dispatchEvent(new CustomEvent('custom',{detail:7}));" +
            "document.addEventListener('click',()=>document.title=log.join(','));</script></body>")
        p.dispatchClick(p.doc.getElementById("x")!!)
        p.dispatchClick(p.doc.getElementById("x")!!)
        assertEquals("d7,1,on,on", titleOf(p))
    }

    private fun result(body: String, script: String): String {
        val p = page("<head></head><body>$body<script>try { document.title = [$script].join('|') } catch (e) { document.title = 'ERR ' + e }</script></body>")
        return titleOf(p)
    }

    @Test fun styleClassListDataset() {
        assertEquals("red|10px|color: red; margin-top: 10px;|a c b|true|false|7|1",
            result("<p id=p class='a b' data-foo-bar=7 style='color:blue'></p>",
                "(s=document.getElementById('p').style, s.color='red', s.marginTop='10px', s.color), s.marginTop, s.cssText," +
                " (c=document.getElementById('p').classList, c.add('c'), c.toggle('b'), c.toggle('b'), c.remove('zz'), c.value), c.contains('a'), c.contains('zz')," +
                " document.getElementById('p').dataset.fooBar, (document.getElementById('p').dataset.x='1', document.getElementById('p').getAttribute('data-x'))"))
    }

    @Test fun urlAndSearchParams() {
        assertEquals("https://a.test/x/y?q=1&r=a+b#h|a.test|/x/y|1?|a b|https://a.test/x/z?k=v",
            result("", "(u=new URL('/x/y?q=1&r=a+b#h','https://a.test/base')).href, u.hostname, u.pathname, u.searchParams.get('q') + '?'," +
                " u.searchParams.get('r'), (new URL('z?k=v', 'https://a.test/x/y')).href"))
        assertEquals("ERR TypeError: Failed to construct 'URL': Invalid URL", result("", "new URL('nope')"))
        assertEquals("a=1&b=x+y|2", result("", "(p=new URLSearchParams({a:1}), p.append('b','x y'), p.toString()), [...p].length"))
    }

    @Test fun imageStorageAndMisc() {
        assertEquals("IMG|50|hello||aGk=|hi|true",
            result("", "(i=new Image(50,20)).tagName, i.getAttribute('width'), (localStorage.setItem('k','hello'), localStorage.getItem('k'))," +
                " localStorage.getItem('zz'), btoa('hi'), atob('aGk='), matchMedia('(min-width:1px)').matches"))
    }

    @Test fun noscriptIsRenderedOnlyWhenScriptsAreOff() {
        val html = "<body><noscript><p id=ns>no js</p></noscript></body>"
        assertNotNull(page(html, js = false).doc.getElementById("ns"))
        assertNull(page(html, js = true).doc.getElementById("ns"))
    }

    @Test fun runawayScriptsAreAbortedAndLaterScriptsStillRun() {
        val p = Page(platform, HttpClient())
        p.javascriptEnabled = true; p.scriptBudgetMs = 300
        p.loadHtml("<body><p id=a>x</p><script>for(;;){}</script><script>document.getElementById('a').textContent='after'; setTimeout(function(){ while(true){} },1); setTimeout(function(){ document.title='timer-ok' },5)</script></body>", "https://example.test/")
        assertEquals("after", p.doc.getElementById("a")!!.textContent)
        assertEquals("timer-ok", p.title)
        assertTrue(logs.any { it.contains("ran too long") }, logs.toString())
    }

    @Test fun shutdownStopsARunningScript() {
        val r = app.palladium.engine.js.Realm()
        var err: Throwable? = null
        val t = Thread { try { r.runScript("while(true){}", "x") } catch (e: Throwable) { err = e } }
        t.start(); Thread.sleep(200)
        r.interrupted = true
        t.join(5000)
        assertFalse(t.isAlive)
        assertTrue(err is app.palladium.engine.js.ScriptTerminated, err.toString())
    }
}
