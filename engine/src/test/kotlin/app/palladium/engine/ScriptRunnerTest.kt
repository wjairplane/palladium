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
        val p = page("<body><p id=a>old</p><script>document.getElementById('a').textContent = 'new ' + location.pathname + location.search;</script><script type='module'>document.body.setAttribute('data-x','no')</script></body>")
        assertEquals("new /a/b?q=1", p.doc.getElementById("a")!!.textContent)
        assertNull(p.doc.body!!.getAttribute("data-x"))
    }

    @Test fun timersRunInOrderAndTitleReflectsScripts() {
        val p = page("<head><title>t</title></head><body><script>var out=[]; setTimeout(()=>{out.push('b'); document.title='done:'+out.join('')},20); setTimeout(()=>out.push('a'),10); var n=0; var h=setInterval(()=>{ if(++n==2) clearInterval(h) },5); console.log('hi')</script></body>")
        assertEquals("done:ab", p.title)
        assertTrue(logs.contains("console: hi"))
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
}
