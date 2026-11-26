package app.palladium.desktop

import app.palladium.engine.layout.*
import app.palladium.engine.net.*
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO

object AwtPlatform : Platform {
    override val measurer: TextMeasurer = AwtMeasurer
    override val imageAccept: String = "image/webp,image/png,image/jpeg,image/gif,image/svg+xml,image/*;q=0.8,*/*;q=0.5"   // Java ImageIO cannot decode WebP/AVIF: webpStandIn reads the header
    override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = try {
        ImageIO.read(ByteArrayInputStream(bytes))?.let { ImageInfo(it.width.toDouble(), it.height.toDouble(), it) } ?: webpStandIn(bytes)
    } catch (e: Exception) { null }
    /** Java cannot decode WebP (Android can): a grey picture of the size in the file's header stands in, so layout and paint see what the device sees. */
    private fun webpStandIn(b: ByteArray): ImageInfo? {
        fun u(i: Int) = b[i].toInt() and 0xFF
        if (b.size < 30 || String(b, 0, 4, java.nio.charset.StandardCharsets.ISO_8859_1) != "RIFF" || String(b, 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1) != "WEBP") return null
        val (w, h) = when (String(b, 12, 4, java.nio.charset.StandardCharsets.ISO_8859_1)) {
            "VP8 " -> (u(26) or (u(27) shl 8) and 0x3FFF) to (u(28) or (u(29) shl 8) and 0x3FFF)
            "VP8L" -> { val v = u(21) or (u(22) shl 8) or (u(23) shl 16) or (u(24) shl 24); ((v and 0x3FFF) + 1) to (((v shr 14) and 0x3FFF) + 1) }
            "VP8X" -> (1 + (u(24) or (u(25) shl 8) or (u(26) shl 16))) to (1 + (u(27) or (u(28) shl 8) or (u(29) shl 16)))
            else -> return null
        }
        if (w <= 0 || h <= 0) return null
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB); val g = img.createGraphics(); g.color = java.awt.Color(0x80, 0x90, 0xA0); g.fillRect(0, 0, w, h); g.dispose()
        return ImageInfo(w.toDouble(), h.toDouble(), img)
    }
    override fun log(msg: String) { System.err.println(msg) }
    /**
     * Audio and video: none on the desktop (no decoders here); with PALLADIUM_MEDIA=fake the elements get [FakeMediaPlatform], which decodes nothing and
     * reports what a test or tool tells it (see its players), so media pages can be loaded, laid out and painted with the control bars.
     */
    val fakeMedia = app.palladium.engine.media.FakeMediaPlatform()
    override val media: app.palladium.engine.media.MediaPlatform? get() = if (System.getenv("PALLADIUM_MEDIA") == "fake") fakeMedia else null
}

/** The first layout asked for the fonts its text uses; wait for them (bounded) so the layouts that follow have them, as a browser's relayout does. */
fun waitForFonts(page: Page, maxMs: Long = 20000) {
    val end = System.currentTimeMillis() + maxMs
    while (page.fontSet.loading && System.currentTimeMillis() < end) Thread.sleep(20)
    if (page.fontSet.stats.requests.get() > 0) System.err.println("fonts: ${page.fontSet.stats.requests.get()} requested, ${page.fontSet.stats.loaded.get()} loaded, ${page.fontSet.stats.failed.get()} failed, ${page.fontSet.stats.bytes.get()} bytes downloaded, ${page.fontSet.stats.decodeMs.get()} ms fetch+decode")
}

/** Usage: render <url|file> <out.png> [deviceWidth] [maxHeight] */
fun main(args: Array<String>) {
    val src = args.getOrNull(0) ?: error("usage: render <url|file> <out.png> [width] [height]")
    val out = args.getOrNull(1) ?: "out.png"
    val dw = args.getOrNull(2)?.toDouble() ?: 412.0
    val maxH = args.getOrNull(3)?.toDouble() ?: 2400.0
    val http = HttpClient(); Snapshot.install(http)
    val page = Page(AwtPlatform, http)
    page.javascriptEnabled = System.getenv("PALLADIUM_JS") == "1"
    System.getenv("PALLADIUM_JS_MS")?.toLongOrNull()?.let { page.virtualTimerMs = it }   // how many virtual ms of timers to run (default 3000)
    page.deviceWidth = dw; page.deviceHeight = 900.0
    val t0 = System.currentTimeMillis()
    if (File(src).exists()) page.loadHtml(File(src).readText(), File(src).toURI().toString()) else page.load(src)
    val t1 = System.currentTimeMillis()
    if (System.getenv("PALLADIUM_FONTS") == "0") page.fontSet.enabled = false
    page.layout()
    waitForFonts(page)
    page.prefetchCssImages(); Snapshot.finish()
    val tree = page.layout()
    val t2 = System.currentTimeMillis()
    System.getenv("PALLADIUM_DEBUG_IMG")?.let { k -> for ((u, v) in page.images) if (k in u) System.err.println("image $u -> ${if (v is app.palladium.engine.layout.ImageInfo) "${v.width}x${v.height}" else v.toString().take(40)}") }
    System.getenv("PALLADIUM_DEBUG_CLASS")?.let { cls ->
        for ((e, cs) in tree.styles) if (cls in (e.getAttribute("class") ?: "").split(' ')) { val bx = tree.boxes[e]; System.err.println("<${e.tagName} .$cls> display=${cs.display} position=${cs.position} float=${cs.float} width=${cs.width} visibility=${cs.visibility} overflow=${cs.overflowX} box=${bx?.let { "x=${it.x} y=${it.y} w=${it.w} h=${it.h}" }}"); var q = e.parent; while (q is app.palladium.engine.dom.Element) { val b2 = tree.boxes[q]; val c2 = tree.styles[q]; System.err.println("    ^ <${q.tagName} class='${q.getAttribute("class") ?: ""}'> display=${c2?.display} float=${c2?.float} width=${c2?.width} box=${b2?.let { "w=${it.w} h=${it.h}" }}"); q = q.parent; if (q is app.palladium.engine.dom.Element && q.tagName.equals("section", true)) break } }
    }
    val scale = page.initialScale
    val h = minOf(maxH, page.contentHeight * scale).toInt().coerceAtLeast(100)
    val img = BufferedImage(dw.toInt(), h, BufferedImage.TYPE_INT_ARGB)
    val g2 = img.createGraphics()
    val gfx = AwtGfx(g2, img.width, img.height)
    gfx.save(); gfx.concat(scale, 0.0, 0.0, scale, 0.0, 0.0)
    page.paint(gfx, PaintOptions(viewportW = page.layoutWidth, viewportH = h / scale))
    gfx.restore()
    ImageIO.write(img, "png", File(out))
    System.err.println("load ${t1 - t0}ms layout ${t2 - t1}ms paint ${System.currentTimeMillis() - t2}ms  title='${page.title}' layoutW=${page.layoutWidth} contentH=${page.contentHeight}")
    page.shutdown()
}
