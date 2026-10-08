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
    val page = Page(AwtPlatform, HttpClient())
    page.javascriptEnabled = System.getenv("PALLADIUM_JS") == "1"
    page.deviceWidth = dw; page.deviceHeight = 900.0
    val t0 = System.currentTimeMillis()
    if (File(src).exists()) page.loadHtml(File(src).readText(), File(src).toURI().toString()) else page.load(src)
    val t1 = System.currentTimeMillis()
    page.layout()
    page.prefetchCssImages()
    val tree = page.layout()
    val t2 = System.currentTimeMillis()
    System.getenv("PALLADIUM_DEBUG_CLASS")?.let { cls ->
        for ((e, cs) in tree.styles) if (cls in (e.getAttribute("class") ?: "").split(' ')) System.err.println("<${e.tagName} .$cls> display=${cs.display} position=${cs.position} visibility=${cs.visibility} overflow=${cs.overflowX}")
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
