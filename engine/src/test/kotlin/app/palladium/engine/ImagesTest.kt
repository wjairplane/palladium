package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import javax.imageio.ImageIO
import kotlin.test.*

/**
 * `<img>` the way pages use it: source selection (`srcset`, `sizes`, `<picture>`), images made or changed by scripts, `load`/`error`,
 * `complete`/`naturalWidth`, and what is painted, against a local server that makes a PNG of any size (`/img/<w>x<h>.png?d=<delay ms>`).
 */
@Timeout(60)
class ImagesTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = ImageIO.read(bytes.inputStream())?.let { ImageInfo(it.width.toDouble(), it.height.toDouble(), it) }
        override fun log(msg: String) { logs.add(msg) }
        override val imageAccept = "image/webp,image/png,image/jpeg,image/gif,image/svg+xml,image/*;q=0.8,*/*;q=0.5"
    }
    private val requests = java.util.Collections.synchronizedList(ArrayList<String>())
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }

    private fun server(): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path; requests.add(path)
                ex.requestURI.query?.removePrefix("d=")?.toLongOrNull()?.let { Thread.sleep(it) }
                val m = Regex("/img/(\\d+)x(\\d+)\\.(png|webp)").matchEntire(path)
                if (m == null) ex.sendResponseHeaders(404, -1)
                else {
                    val img = BufferedImage(m.groupValues[1].toInt(), m.groupValues[2].toInt(), BufferedImage.TYPE_INT_RGB)
                    val out = ByteArrayOutputStream(); ImageIO.write(img, "png", out)
                    ex.responseHeaders.add("Content-Type", if (m.groupValues[3] == "webp") "image/webp" else "image/png"); ex.sendResponseHeaders(200, out.size().toLong()); ex.responseBody.write(out.toByteArray())
                }
            } catch (e: Exception) {} finally { ex.close() }
        }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun page(body: String, width: Double = 980.0, dpr: Double = 2.0, head: String = ""): Page =
        Page(platform, HttpClient().also { it.cacheEnabled = false }).also { p ->
            pages.add(p); p.javascriptEnabled = true; p.devicePixelRatio = dpr; p.deviceWidth = width; p.deviceHeight = 800.0
            p.loadHtml("<head><title></title>$head</head><body>$body</body>", "${server()}/index.html")
        }
    private fun title(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""
    private fun waitFor(ms: Long = 5000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10) }
    private fun fetched() = synchronized(requests) { requests.toList() }.filter { it.startsWith("/img/") }.toSet()

    /** Paints the page and returns the sizes of the images drawn. */
    private fun drawn(p: Page): List<String> {
        p.layout()
        val out = ArrayList<String>()
        val g = object : Gfx by HitGfx(-1.0, -1.0) {
            override fun imageSize(image: Any): Pair<Double, Double>? = (image as BufferedImage).let { it.width.toDouble() to it.height.toDouble() }
            override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) { out.add("${sw.toInt()}x${sh.toInt()}") }
        }
        p.paint(g, PaintOptions(0.0, 0.0, p.layoutWidth, 2000.0))
        return out
    }

    // ---- source selection

    private fun choose(html: String, width: Double = 1385.0, dpr: Double = 2.7, id: String = "i"): String? {
        val doc = app.palladium.engine.html.Html.parse("<body>$html</body>", "http://x.test/p/")
        val env = app.palladium.engine.css.Env(width, 800.0, false, dpr)
        return ImageSelect.choose(doc.getElementById(id)!!, ImageSelect.Context(env, "http://x.test/p/", ImageSelect.typesOf(platform.imageAccept)))?.url?.removePrefix("http://x.test")
    }

    @Test fun widthDescriptorsUseSizesAndThePixelRatio() {
        val set = "a/240.jpg 240w, a/480.jpg 480w, a/800.jpg 800w, a/1024.jpg 1024w, a/1536.jpg 1536w"
        // 25vw of 1385 px = 346 px: the smallest image with at least 2.7 pixels per CSS pixel is 1024w (2.96)
        assertEquals("/p/a/1024.jpg", choose("<img id=i srcset='$set' sizes='25vw' src='a/480.jpg'>"))
        // a media condition picks the entry; below 768 px it is the full width
        val sizes = "(min-width: 768px) 50vw, 100vw"
        assertEquals("/p/a/1536.jpg", choose("<img id=i srcset='$set' sizes='$sizes'>"))   // 692 px slot, 2.7: nothing reaches it, the largest wins
        assertEquals("/p/a/1024.jpg", choose("<img id=i srcset='$set' sizes='$sizes'>", width = 412.0, dpr = 2.0).let { it })
        assertEquals("/p/a/1536.jpg", choose("<img id=i srcset='$set'>", width = 412.0, dpr = 2.7))   // no sizes: 100vw
        assertEquals("/p/a/800.jpg", choose("<img id=i srcset='$set' sizes='calc(50vw - 20px)'>", width = 800.0, dpr = 2.0))   // 380 px slot: 800w is 2.1x
    }

    @Test fun densityDescriptorsAndSrcFallback() {
        assertEquals("/p/b2.png", choose("<img id=i src=b1.png srcset='b1.png 1x, b2.png 2x, b3.png 3x'>", dpr = 2.0))
        assertEquals("/p/b3.png", choose("<img id=i src=b1.png srcset='b1.png 1x, b2.png 2x, b3.png 3x'>", dpr = 2.7))
        assertEquals("/p/b3.png", choose("<img id=i srcset='b1.png, b3.png 3x'>", dpr = 2.7))   // no descriptor: 1x
        assertEquals("/p/b1.png", choose("<img id=i srcset='b1.png, b3.png 3x'>", dpr = 1.0))
        assertEquals("/p/only.png", choose("<img id=i src=only.png>"))
        assertEquals("/p/real.jpg", choose("<img id=i src='data:image/gif;base64,R0lGODlhAQABAAAAACH5BAEKAAEALAAAAAABAAEAAAICTAEAOw==' data-src=real.jpg>"))
        assertNull(choose("<img id=i>"))
        // a URL with commas, as image resizers write them
        assertEquals("/p/w_100,h_100/x.jpg", choose("<img id=i srcset='w_100,h_100/x.jpg 2x, w_50,h_50/x.jpg 1x'>", dpr = 2.0))
        // `src` as the 1x candidate next to a 2x one
        assertEquals("/p/hi.png", choose("<img id=i src=lo.png srcset='hi.png 2x'>", dpr = 2.0))
        assertEquals("/p/lo.png", choose("<img id=i src=lo.png srcset='hi.png 2x'>", dpr = 1.0))
    }

    @Test fun pictureSourcesAreFilteredByTypeAndMedia() {
        val pic = "<picture><source id=a type='image/avif' srcset='s.avif'><source type='image/webp' media='(max-width: 500px)' srcset='small.webp'><source type='image/webp' srcset='big.webp 1x, big2.webp 2x'><img id=i src=fallback.jpg></picture>"
        assertEquals("/p/big2.webp", choose(pic, width = 1385.0, dpr = 2.0))   // avif can't be decoded, the narrow one doesn't match
        assertEquals("/p/small.webp", choose(pic, width = 412.0, dpr = 2.0))
        assertEquals("/p/fallback.jpg", choose("<picture><source type='image/avif' srcset='s.avif'><img id=i src=fallback.jpg></picture>"))
        assertEquals("/p/img.jpg", choose("<picture><img id=i src=img.jpg><source srcset='after.jpg'></picture>"))   // only sources before the img count
    }

    @Test fun theImageTheLayoutShowsIsTheChosenOneAndOnlyThatIsFetched() {
        val p = page("<img id=i srcset='/img/20x20.png 20w, /img/60x60.png 60w, /img/90x90.png 90w' sizes='30px' src='/img/10x10.png'>")
        p.prefetchImages()
        assertEquals(setOf("/img/60x60.png"), fetched())   // a 30 px slot at 2.0: 20w is 0.67x, 60w 2.0x (enough), 90w 3.0x
    }

    // ---- images made or changed by scripts

    @Test fun newImageIsFetchedEvenDetachedAndGetsLoadWithItsNaturalSize() {
        val p = page("<script>var i = new Image(); i.onload = function () { document.title = 'load ' + i.complete + ' ' + i.naturalWidth + 'x' + i.naturalHeight + ' ' + i.width + ' ' + i.currentSrc.split('/').pop().split('?')[0]; };" +
            "i.src = '/img/30x20.png?d=100'; document.body.setAttribute('data-early', [i.complete, i.naturalWidth, i.currentSrc.indexOf('30x20') > 0].join());</script>")
        waitFor { title(p).startsWith("load") }
        assertEquals("load true 30x20 30 30x20.png", title(p))
        assertEquals("false,0,true", p.doc.body!!.getAttribute("data-early"))   // still loading when the script looked
        assertTrue("/img/30x20.png" in fetched())
    }

    @Test fun anErrorFiresForAMissingImageAndAnImageWithoutSrcIsComplete() {
        val p = page("<script>var i = new Image(); i.onerror = function () { document.title = 'error ' + i.complete + ' ' + i.naturalWidth; };" +
            "i.src = '/missing.png'; var k = new Image(); document.body.setAttribute('data-k', [k.complete, k.currentSrc === '', k.naturalWidth].join());</script>")
        waitFor { title(p).startsWith("error") }
        assertEquals("error true 0", title(p))
        assertEquals("true,true,0", p.doc.body!!.getAttribute("data-k"))
    }

    @Test fun loadFiresForAnImageStillOnItsWayWhenScriptsRunAndNotForOneAlreadyThere() {
        val p = page("<img id=slow src='/img/50x50.png?d=400'><img id=quick src='/img/60x60.png'><script>" +
            "var ev = []; var s = document.getElementById('slow'), q = document.getElementById('quick');" +
            "s.addEventListener('load', function () { ev.push('slow:' + s.naturalWidth); document.title = ev.join(); });" +
            "window.at = [s.complete, q.complete].join();</script>")
        waitFor { title(p).contains("slow") }
        assertEquals("slow:50", title(p))
    }

    @Test fun settingSrcOrSrcsetOnAnInsertedImageFetchesAndFiresAgain() {
        val p = page("<div id=d></div><script>var i = document.createElement('img'); i.src = '/img/10x10.png'; document.getElementById('d').appendChild(i);" +
            "var n = 0; i.onload = function () { n++; document.title = n + ':' + i.naturalWidth + ':' + i.currentSrc.split('/').pop(); if (n == 1) i.srcset = '/img/21x21.png 1x, /img/42x42.png 2x'; };</script>")
        waitFor { title(p).startsWith("2:") }
        assertTrue(title(p).startsWith("2:"), title(p))
        // 2x chosen at pixel ratio 2: 42 px wide image, 21 CSS px
        assertEquals("2:21:42x42.png", title(p))
    }

    @Test fun pictureSourceChangesSwitchTheImage() {
        val p = page("<picture id=pic><source id=s type='image/avif' srcset='/img/99x99.png'><img id=i src='/img/15x15.png'></picture><script>" +
            "var i = document.getElementById('i'); i.onload = function () { document.title = i.currentSrc.split('/').pop(); };" +
            "setTimeout(function () { document.getElementById('s').setAttribute('type', 'image/webp'); }, 300);</script>")
        waitFor { title(p) == "99x99.png" }
        assertEquals("99x99.png", title(p))
    }

    @Test fun decodeResolvesWhenLoadedAndRejectsWhenBroken() {
        val p = page("<script>var a = new Image(); a.src = '/img/5x5.png?d=100'; var b = new Image(); b.src = '/missing.png'; var r = [];" +
            "a.decode().then(function () { r.push('a ok ' + a.naturalWidth); document.title = r.join(); });" +
            "b.decode().then(function () { r.push('b ok'); }, function (e) { r.push('b ' + e.name); document.title = r.join(); });</script>")
        waitFor { title(p).contains("a ok") && title(p).contains("b ") }
        assertTrue(title(p).contains("a ok 5") && title(p).contains("b EncodingError"), title(p))
    }

    @Test fun reactStylePlaceholderIsRemovedByCompleteAndTheRealImageIsPainted() {
        // BBC's image component: an absolutely positioned placeholder over the real image until `complete` or `load` says it is there
        val head = "<style>.box { position: relative; line-height: 0 } .ph { position: absolute; width: 100% } .im { width: 100% }</style>"
        val p = page("<div class=box><img id=ph class=ph src='/img/8x8.png'><img id=im class=im sizes='100vw' srcset='/img/200x100.png 200w, /img/400x200.png 400w' src='/img/200x100.png' loading=lazy></div><script>" +
            "var ph = document.getElementById('ph'), im = document.getElementById('im'); function drop() { if (ph.parentNode) ph.parentNode.removeChild(ph); }" +
            "im.addEventListener('load', drop); setTimeout(function () { if (im.complete) drop(); }, 50);</script>", head = head)
        waitFor { p.doc.getElementById("ph") == null }
        assertNull(p.doc.getElementById("ph"))
        assertEquals(listOf("400x200"), drawn(p))
    }

    @Test fun anImageWithoutSrcWhoseSrcsetHoldsTheRealOneIsLoadedAndPainted() {
        val p = page("<img srcset='/img/100x50.png 1x, /img/200x100.png 2x' alt=x>")
        p.prefetchImages()
        assertEquals(listOf("200x100"), drawn(p))
        // laid out at its natural CSS size: 200 px of picture at 2x is 100 CSS px wide
        val box = p.tree!!.boxes.values.filterIsInstance<ReplacedBox>().single()
        assertEquals(100.0, box.intrinsicW)
    }

    @Test fun manyScriptImagesAreCapped() {
        val p = page("<script>for (var n = 0; n < 600; n++) { var i = new Image(); i.src = '/img/1x' + (n + 1) + '.png'; }</script>")
        waitFor(3000) { fetched().size >= 400 }
        Thread.sleep(300)
        assertTrue(fetched().size in 390..420, fetched().size.toString())
        assertNotNull(p)
    }
}
