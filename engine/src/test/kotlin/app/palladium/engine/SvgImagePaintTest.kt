package app.palladium.engine

import app.palladium.engine.layout.FontSpec
import app.palladium.engine.layout.ImageInfo
import app.palladium.engine.layout.TextMeasurer
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.Page
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.*
import kotlin.test.Test
import kotlin.test.assertEquals

class SvgImagePaintTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec) = 8.0 * text.length
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }

    private fun svg(viewBox: String = "") =
        """<svg xmlns="http://www.w3.org/2000/svg" width="128" height="128" $viewBox>
            <rect x="32" y="25%" width="64" height="50%" fill="red"/>
        </svg>"""

    private fun drawnRect(body: String, image: String = svg()): List<Double> {
        val http = HttpClient().also {
            it.replay = { req ->
                if (req.url == "https://example.test/icon.svg") {
                    Response(req.url, 200, mapOf("content-type" to listOf("image/svg+xml")), image.toByteArray())
                } else null
            }
        }
        val page = Page(platform, http)
        try {
            page.deviceWidth = 400.0
            page.loadHtml(
                """<!doctype html><style>body{margin:0}img,svg,.background{display:block;width:64px;height:80px}</style>$body""",
                "https://example.test/",
            )
            page.layout()
            page.prefetchCssImages()
            page.layout()
            val rects = ArrayList<List<Double>>()
            val transforms = HitGfx(-1.0, -1.0)
            transforms.trace = { _, x, y, w, h, _ -> rects.add(listOf(x, y, w, h)) }
            val g = object : Gfx by transforms {
                override fun hitArea(x: Double, y: Double, w: Double, h: Double, target: Any?) {}
                override fun fillPath(p: PathData, paint: Paint) {
                    if (paint != Paint.Solid(0xFFFF0000.toInt())) return
                    val lines = p.ops.filterIsInstance<PathData.Op.Line>()
                    val x = lines.minOf { it.x }
                    val y = lines.minOf { it.y }
                    transforms.hitArea(x, y, lines.maxOf { it.x } - x, lines.maxOf { it.y } - y, null)
                }
            }
            page.paint(g, PaintOptions(viewportW = 400.0, viewportH = 200.0))
            return rects.single()
        } finally {
            page.shutdown()
        }
    }

    @Test fun externalSvgScalesFromItsFixedSizeAndFitsInsideTheImageBox() {
        assertEquals(listOf(16.0, 24.0, 32.0, 32.0), drawnRect("<img src=icon.svg style='object-fit:contain'>"))
    }

    @Test fun externalSvgBackgroundScalesToTheBackgroundSize() {
        assertEquals(
            listOf(16.0, 20.0, 32.0, 40.0),
            drawnRect("<div class=background style='background:url(icon.svg) no-repeat;background-size:100% 100%'></div>"),
        )
    }

    @Test fun maskFeatureQueryPaintsAnInlineSvgWithCssEscapes() {
        val body = """
            <style>
            .background { background-color: black }
            @supports (-webkit-mask-image:none) or (mask-image:none) {
                .background {
                    mask-position: center;
                    mask-repeat: no-repeat;
                    mask-size: calc(max(calc(32px + 32px), 10px));
                    mask-image: url("data:image/svg+xml;utf8,<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"128\" height=\22 128\22><rect x=\"32\" y=\"25%\" width=\"64\" height=\"50%\" fill=\"%23ff0000\"/></svg>");
                }
            }
            </style>
            <div class="background"></div>
        """.trimIndent()

        assertEquals(listOf(16.0, 24.0, 32.0, 32.0), drawnRect(body))
    }

    @Test fun inlineSvgUsesTheCssViewport() {
        assertEquals(listOf(32.0, 20.0, 64.0, 40.0), drawnRect(svg()))
    }

    @Test fun explicitViewBoxStillDefinesTheImageCoordinates() {
        assertEquals(listOf(8.0, 24.0, 16.0, 32.0), drawnRect("<img src=icon.svg style='object-fit:contain'>", svg("""viewBox="0 0 256 256"""")))
    }
}
