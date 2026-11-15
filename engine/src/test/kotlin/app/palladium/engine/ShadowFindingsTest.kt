package app.palladium.engine

import app.palladium.engine.paint.Gfx
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.paint.PathData
import kotlin.test.Test
import kotlin.test.assertEquals

/** Bugs MDN's page showed once its components rendered: dialogs, `display: contents` inside a grid, outer box shadows under transparent boxes. Expected values from HTML / CSS Display 3 / CSS Backgrounds 3. */
class ShadowFindingsTest {
    @Test fun dialogOpensAndCloses() {
        val o = PageRun.lines("""
            var d = document.getElementById('d'), log = [];
            d.addEventListener('close', function () { log.push('close:' + d.returnValue); });
            print([d.open, getComputedStyle(d).display].join(' '));
            d.showModal(); print([d.open, d.hasAttribute('open'), getComputedStyle(d).display, getComputedStyle(d).position].join(' '));
            try { d.showModal(); } catch (e) { print(e.name); }
            d.close('ok'); print([d.open, getComputedStyle(d).display, log.join()].join(' '));
            d.show(); print(d.open); d.open = false; print(d.open);
            var t = document.createElement('input'); t.select(); t.setSelectionRange(0, 0); print('select ok');
        """, "<dialog id=d>hi</dialog>")
        assertEquals("false none", o[0]); assertEquals("true true block fixed", o[1]); assertEquals("InvalidStateError", o[2])
        assertEquals("false none close:ok", o[3]); assertEquals("true", o[4]); assertEquals("false", o[5]); assertEquals("select ok", o[6])
    }

    @Test fun childrenOfDisplayContentsInAGridAreGridItems() {
        val o = PageRun.lines("""
            var s = document.getElementById('s'), r = s.getBoundingClientRect(); print([r.left, r.width].join(' '));
        """, "<style>body{margin:0}</style><div style='display:grid;grid-template-columns:100px 100px;height:50px;align-items:center'><div style='display:contents'><span id=s>x</span></div></div>")
        // the span is a grid item (blockified), so it fills its 100 px column instead of shrinking to its text
        assertEquals("0 100", o[0])
    }

    @Test fun outerShadowIsClippedOutOfTheBorderBox() {
        val p = PageRun.page("<!doctype html><style>body{margin:0}</style><a href=x style='display:inline-block;box-shadow:-2px 0 0 #000'>link</a>")
        val calls = ArrayList<String>()
        val g = object : Gfx by HitGfx(-1.0, -1.0) {
            override fun save() { calls.add("save") }
            override fun restore() { calls.add("restore") }
            override fun clipPath(path: PathData) { calls.add("clip" + if (path.evenOdd) "-out" else "") }
            override fun drawShadow(path: PathData, color: Int, blur: Double) { calls.add("shadow") }
        }
        p.paintTree(p.ensureLayout(), g, PaintOptions(0.0, 0.0, p.layoutWidth, 600.0))
        val i = calls.indexOf("shadow")
        assertEquals(listOf("save", "clip-out", "shadow", "restore"), calls.subList(i - 2, i + 2))
    }
}
