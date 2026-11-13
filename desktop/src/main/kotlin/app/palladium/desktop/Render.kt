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
    override val imageAccept: String = "image/png,image/jpeg,image/gif,image/svg+xml,image/*;q=0.5"   // Java ImageIO cannot decode WebP/AVIF
    override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = try {
        ImageIO.read(ByteArrayInputStream(bytes))?.let { ImageInfo(it.width.toDouble(), it.height.toDouble(), it) }
    } catch (e: Exception) { null }
    override fun log(msg: String) { System.err.println(msg) }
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
    page.layout()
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
