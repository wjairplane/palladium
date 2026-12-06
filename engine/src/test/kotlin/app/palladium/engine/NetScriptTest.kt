package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.*

class NetScriptTest {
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
    private val servers = ArrayList<HttpServer>()
    @AfterTest fun stop() = servers.forEach { it.stop(0) }

    private fun server(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> try { handler(ex) } finally { ex.close() } }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }
    private fun HttpExchange.reply(body: String, status: Int = 200, type: String = "text/plain", vararg headers: Pair<String, String>) {
        val b = body.toByteArray(); responseHeaders.add("Content-Type", type)
        for ((k, v) in headers) responseHeaders.add(k, v)
        sendResponseHeaders(status, if (b.isEmpty()) -1 else b.size.toLong()); if (b.isNotEmpty()) responseBody.write(b)
    }

    private fun title(base: String, script: String, referrer: String? = null): String {
        val p = Page(platform, HttpClient().also { it.cacheEnabled = false }).also { it.javascriptEnabled = true; it.referrer = referrer ?: "" }
        p.loadHtml("<head></head><body><script>$script</script></body>", "$base/index.html")
        return p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: "NO TITLE; logs=$logs"
    }

    @Test fun fetchTextJsonPostAndStatus() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/j" -> ex.reply("""{"a":[1,2]}""", type = "application/json", headers = arrayOf("X-Test" to "yes"))
                "/echo" -> ex.reply(ex.requestMethod + ":" + ex.requestHeaders.getFirst("Content-Type") + ":" + String(ex.requestBody.readBytes()))
                else -> ex.reply("nope", 404)
            }
        }
        assertEquals("200|true|yes|2|POST:text/plain;charset=UTF-8:hi|404|false",
            title(base, "fetch('/j').then(r=>Promise.all([r.status,r.ok,r.headers.get('x-test'),r.json().then(j=>j.a.length)]))" +
                ".then(a=>fetch('/echo',{method:'POST',body:'hi'}).then(r=>r.text()).then(t=>a.concat(t)))" +
                ".then(a=>fetch('/missing').then(r=>a.concat(r.status,r.ok))).then(a=>document.title=a.join('|'))"))
    }

    /** Response bodies are shared between a response and its clone and dropped once read; none of that may show: each reader gets its own copy. */
    @Test fun responseCloneAndBodyReadsStayIndependent() {
        val base = server { ex -> ex.reply("hello world", type = "text/plain") }
        val out = title(base, """
            fetch('/x').then(async r => {
              const c = r.clone(), c2 = c.clone();
              const ab = await r.arrayBuffer();
              new Uint8Array(ab)[0] = 88;                       // changing what arrayBuffer() returned must not touch the clones
              const used = r.bodyUsed, t = await c.text();
              let again = 'no'; try { await r.text(); } catch (e) { again = e.constructor.name; }
              let cl = 'no'; try { r.clone(); } catch (e) { cl = e.constructor.name; }
              const bl = await c2.blob(); const ab2 = await bl.arrayBuffer();
              new Uint8Array(ab2)[1] = 89;                       // and a blob's bytes are its own
              const t2 = await c2.headers.get('content-type');
              return [new TextDecoder().decode(ab), used, t, again, cl, bl.size, await bl.text(), t2, c.bodyUsed, c2.bodyUsed].join('|');
            }).then(s => document.title = s, e => document.title = 'ERR ' + e)""")
        assertEquals("Xello world|true|hello world|TypeError|TypeError|11|hello world|text/plain|true|true", out)
    }

    @Test fun xhrAndCookies() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/set" -> ex.reply("ok", headers = arrayOf("Set-Cookie" to "a=1; Path=/", "Set-Cookie" to "h=2; HttpOnly"))
                "/see" -> ex.reply("cookie=" + (ex.requestHeaders.getFirst("Cookie") ?: ""))
                else -> ex.reply("x", 404)
            }
        }
        assertEquals("a=1|a=1,b=2,h=2|4|text",
            title(base, "var x=new XMLHttpRequest(); x.open('GET','/set'); x.onload=function(){ var c=document.cookie; document.cookie='b=2';" +
                "var y=new XMLHttpRequest(); y.open('GET','/see',false); y.send(); document.title=[c,y.responseText.slice(7).split('; ').sort().join(','),y.readyState,'text'].join('|'); }; x.send();"))
    }

    @Test fun corsIsEnforced() {
        val other = server { ex -> if (ex.requestURI.path == "/open") ex.reply("shared", headers = arrayOf("Access-Control-Allow-Origin" to "*")) else ex.reply("secret") }
        val base = server { ex -> ex.reply("page") }
        assertEquals("shared|blocked",
            title(base, "fetch('$other/open').then(r=>r.text()).then(t=>fetch('$other/closed').then(()=>t+'|leaked',()=>t+'|blocked')).then(s=>document.title=s)"))
    }

    /** `fetch(url, { mode: 'no-cors' })` (analytics beacons) sends the request and resolves with an opaque response, with or without CORS headers; a plain cross-origin fetch still rejects. */
    @Test fun noCorsFetchResolvesOpaque() {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val other = server { ex -> hits.incrementAndGet(); ex.reply("secret ${ex.requestHeaders.getFirst("Origin")}") }
        val base = server { ex -> ex.reply("page") }
        assertEquals("0|false|opaque||0|blocked",
            title(base, "fetch('$other/beacon', { mode: 'no-cors', credentials: 'include' }).then(r => r.text().then(t => [r.status, r.ok, r.type, t, t.length]))" +
                ".then(a => fetch('$other/plain').then(() => a.concat('leaked'), () => a.concat('blocked'))).then(a => document.title = a.join('|'))"))
        assertEquals(2, hits.get())
    }

    @Test fun documentExtrasAndEncoding() {
        val base = server { ex -> ex.reply("x") }
        assertEquals("http://ref.test/|3|hi|AbortError|2",
            title(base, "document.write('<p id=w>w</p>'); var fr=document.createDocumentFragment(); fr.appendChild(document.createElement('i')); fr.appendChild(document.createElement('b')); document.body.appendChild(fr);" +
                "var c=new AbortController(); c.abort(); var n=document.getElementsByTagName('p').length + document.getElementsByTagName('i').length + document.getElementsByTagName('b').length;" +
                "document.title=[document.referrer, n, new TextDecoder().decode(new TextEncoder().encode('hi')), c.signal.reason.name, document.scripts.length+1].join('|')", referrer = "http://ref.test/"))
    }
}
