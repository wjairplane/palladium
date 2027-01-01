package app.palladium.engine

import app.palladium.engine.dom.*
import app.palladium.engine.layout.*
import app.palladium.engine.paint.*
import kotlin.test.*
import app.palladium.engine.selftest.findTapTarget

/** What a tap lands on: the topmost visible box, as in a browser. */
class HitTestTest {
    private fun hit(html: String, x: Double, y: Double): Element? {
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", 800.0)
        val node = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, x, y)
        return node as? Element
    }

    @Test fun selfTestTapsOnlyThePaintedControlOrItsDescendant() {
        val t = Pipeline.layoutHtml("""<!doctype html><style>body{margin:0}button{position:absolute;top:0;left:0;width:80px;height:40px}
            #theme{transform:translateX(120px)}</style><button id=covered>Hidden</button>
            <button id=theme>Theme</button><button id=search>Search</button>""", 800.0)
        fun painter() = Painter(t, t.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 800.0, 600.0))
        fun target(id: String) = findTapTarget(t.doc.getElementById(id)!!, t, PaintOptions(), 0.5, 0.5, 40.0 to 20.0) { x, y ->
            HitTest.at(t, ::painter, x, y)
        }
        assertNull(target("covered"))
        val theme = assertNotNull(target("theme"))
        assertTrue(theme.x >= 120.0)
        assertTrue(t.doc.getElementById("theme")!!.flatContains(theme.node))
    }

    /** Wikipedia's main-menu mask: a fixed full-screen label that is hidden (visibility:hidden, opacity:0) until the menu opens. */
    @Test fun hiddenFullScreenOverlayDoesNotTakeTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><label id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;visibility:hidden;opacity:0'></label>", 10.0, 8.0)
        assertEquals("l", h?.getAttribute("id"))
    }

    @Test fun visibleOverlayStillTakesTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><div id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,.5)'></div>", 10.0, 8.0)
        assertEquals("mask", h?.getAttribute("id"))
    }

    @Test fun transparentButVisibleOverlayStillTakesTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><div id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;opacity:0'></div>", 10.0, 8.0)
        assertEquals("mask", h?.getAttribute("id"))
    }

    @Test fun visibleChildOfAHiddenBoxCanBeHit() {
        val h = hit("<div style='visibility:hidden'><a id=l href=/x style='visibility:visible'>link text</a></div>", 10.0, 8.0)
        assertEquals("l", h?.getAttribute("id"))
    }

    @Test fun hiddenInlineAndTextDoNotTakeTheTap() {
        val h = hit("<div id=d style='height:30px'><span id=s style='visibility:hidden'>hidden words here</span></div>", 10.0, 8.0)
        assertEquals("d", h?.getAttribute("id"))
    }

    /** The hit-test Gfx draws nothing and cannot size an image: a loaded video poster or image button must not throw (a Wikipedia tap while a poster was loaded did). */
    @Test fun loadedPosterAndImageButtonDoNotThrow() {
        val host = object : PaintHost { override fun image(url: String): Any? = Any() }
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style><video id=v poster=p.jpg width=250 height=100></video><input id=b type=image src=b.png width=40 height=20>", 800.0)
        val node = HitTest.at(t, { Painter(t, t.layout.measurer, host, PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, 10.0, 10.0)
        assertEquals("v", (node as? Element)?.getAttribute("id"))
    }

    /**
     * The fast hit test (nothing painted that cannot change the answer) agrees with painting everything into the hit Gfx, point by point, on a page
     * with stacking contexts, a fixed overlay, a hidden mask, transforms, an inner scroller, floats, inline boxes, SVG, images, pointer-events and
     * filters, at several scroll positions.
     */
    @Test fun fastHitTestEqualsFullPaintHitTest() {
        val svg = "<svg id=sv width=60 height=40 viewBox='0 0 60 40'><path d='M0 0 L60 0 L60 40 Z M10 10 l5 5' fill='red'/><rect x=5 y=5 width=10 height=10 transform='rotate(10 5 5)'/></svg>"
        val html = """<!doctype html><style>body{margin:0;font:14px sans-serif} .f{float:left;width:90px;height:50px;background:#ccc}
            .z{position:relative;z-index:2;top:-12px;background:#fa0} .sc{height:80px;overflow:auto;width:300px} .t{transform:translate(20px,5px) rotate(3deg);width:120px;height:30px}
            .o{opacity:.5;filter:blur(2px)} .pn{pointer-events:none;position:absolute;left:30px;top:200px;width:100px;height:40px}</style>
            <div id=hd style='height:40px'>head <a id=l1 href=/a>one</a> <span id=sp style='padding:3px;background:#eee'>span <b id=b>bold</b></span></div>
            <div class=f id=f1></div><div class=f id=f2></div><p id=p1 style='margin:0;height:60px'>text between floats and more text to wrap around the floats for a while</p>
            <div class='z' id=z1>raised</div><div class=sc id=sc><div style='height:400px'><p id=in1>inner one</p><p style='margin-top:150px' id=in2>inner two</p></div></div>
            <div class='t' id=tr>transformed</div><div class=o id=op style='height:40px;background:#9cf'>faded</div>$svg
            <div class=pn id=pn></div><label id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;visibility:hidden'></label>
            <div id=fx style='position:fixed;right:0;bottom:0;width:120px;height:50px;background:#333'></div>
            <div style='height:1500px' id=tall></div>"""
        val t = Pipeline.layoutHtml(html, 800.0)
        for (sy in doubleArrayOf(0.0, 120.0, 700.0, 1300.0)) {
            val opts = PaintOptions(0.0, sy, 800.0, 600.0)
            var checked = 0
            var y = 1.0; while (y < 600) { var x = 1.0; while (x < 800) {
                val full = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, opts).also { it.cullMargin = 0.0 } }, x, y, full = true)
                val fast = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, opts).also { it.cullMargin = 0.0 } }, x, y)
                assertSame(full, fast, "scrollY=$sy at ($x,$y): full=${(full as? Element)?.id ?: full} fast=${(fast as? Element)?.id ?: fast}")
                checked++; x += 13.0 }; y += 7.0 }
            assertTrue(checked > 4000)
        }
    }

    /** Wikipedia's reference number: the link's text sits in a span with pointer-events:none, and the tap must still reach the link. */
    @Test fun pointerEventsNoneOnInlineTextLetsTheEnclosingInlineTakeTheTap() {
        val html = "<p style='margin:0'>text <sup id=su><a id=ref href=#n><span id=num style='pointer-events:none'>[1]</span></a></sup> more</p>"
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", 800.0)
        val g = Geometry.of(t, 800.0, 600.0)
        val r = g.clientRects(t.doc.getElementById("ref")!!, 0.0, 0.0).first()
        for (full in listOf(false, true)) {
            val node = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, r.x + r.w / 2, r.y + r.h / 2, full)
            var e: Node? = node; while (e != null && e !is Element) e = e.parent
            assertEquals("ref", (e as? Element)?.id, "full=$full")
        }
    }

    @Test fun pointerEventsNoneWithoutAnEnclosingInlineFallsToTheBlock() {
        val h = hit("<div id=d style='height:30px'><span id=s style='pointer-events:none'>words here</span></div>", 10.0, 8.0)
        assertEquals("d", h?.getAttribute("id"))
    }

    /** Floats paint above the block boxes of what follows them in the source: a tap on a floated thumbnail reaches it, not the paragraph beside it. */
    @Test fun aFloatIsAboveAFollowingBlock() {
        val html = "<div><div id=f style='float:right;width:120px;height:100px'><a id=l href=/x style='display:block;height:100px'>img</a></div><p id=p style='margin:0'>short text</p><p style='margin:0;height:200px'>more</p></div>"
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", 800.0)
        val node = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, 790.0, 50.0)
        val h = node as? Element
        assertEquals("l", h?.getAttribute("id"))
    }

    /** A table row is under the cells of the rows above it that span into it. */
    @Test fun aRowSpannedByAnEarlierCellDoesNotCoverTheCell() {
        val h = hit("<table style='border-spacing:0'><tr id=r1><td id=c rowspan=2 style='width:100px;height:60px'>spanning</td><td>a</td></tr><tr id=r2><td>b</td></tr></table>", 20.0, 45.0)
        assertEquals("c", h?.getAttribute("id"))
    }
}
