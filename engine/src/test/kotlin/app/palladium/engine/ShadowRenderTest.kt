package app.palladium.engine

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.Pipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Shadow DOM in layout, painting, hit testing and style scoping (CSS Scoping Module Level 1; DOM Standard "flat tree"). The expected numbers come from
 * those standards worked out by hand (a text is 8 px per character wide in the test page's measurer), not from this engine's output.
 */
class ShadowRenderTest {
    private val reset = "<style>body{margin:0} i,b,span,p,div,slot{margin:0;padding:0}</style>"
    private fun run(script: String, body: String) = PageRun.lines(script, reset + body)
    /** Prints `x,y,w,h` of an element's border box as the page reports it. */
    private val rect = "function r(e) { var b = e.getBoundingClientRect(); return [b.left, Math.round(b.top * 10) / 10, b.width, b.height].join(','); }\nfunction c(e) { return getComputedStyle(e).color; }\n"

    @Test fun shadowTreeReplacesTheLightChildren() {
        val o = run(rect + """
            var h = document.getElementById('h');
            print(r(h.shadowRoot.getElementById('in')) + ' ' + r(document.getElementById('light')));
            print(h.shadowRoot.getElementById('in').offsetWidth + ' ' + document.getElementById('light').offsetWidth + ' ' + (h.getBoundingClientRect().width === document.documentElement.getBoundingClientRect().width));
        """, "<div id=h><template shadowrootmode=open><div id=in style='width:50px;height:20px'>shadow</div></template><span id=light>light</span></div>")
        // the shadow div is laid out as the host's content; the light span is not in the flat tree (no slot): not rendered, no box
        assertEquals("0,0,50,20 0,0,0,0", o[0])
        assertEquals("50 0 true", o[1])
    }

    @Test fun slottedNodesAreLaidOutAtTheirSlot() {
        val o = run(rect + """
            var s = document.getElementById('s'), t = document.getElementById('t');
            var a = s.getBoundingClientRect(), b = t.getBoundingClientRect();
            print([a.left, a.top, a.width, b.left, b.top, b.width].join(' '));
        """, "<div id=h style='width:300px'><template shadowrootmode=open><div style='padding:10px 20px'><slot></slot></div></template><span id=s>abc</span><span id=t>de</span></div>")
        // inside the padded div: the slotted spans sit one after the other from x = 20, y = 10 + 1.6 (half the leading of a 19.2 px line around a 16 px box), 3 and 2 characters of 8 px
        assertEquals("20 11.6 24 44 11.6 16", o[0])
    }

    @Test fun namedSlotsOrderTheContent() {
        val o = run(rect + """
            print([document.getElementById('a'), document.getElementById('b'), document.getElementById('plain')].map(function (e) { return e.getBoundingClientRect().left; }).join(' '));
        """, "<div id=h style='width:400px'><template shadowrootmode=open><slot name=b></slot><slot></slot><slot name=a></slot></template><i id=a slot=a>AA</i><i id=b slot=b>BBBB</i><i id=plain>c</i></div>")
        // flat order: BBBB (32 px) first, then the default slot's c (8 px), then AA: a at 40, b at 0, c at 32
        assertEquals("40 0 32", o[0])
    }

    @Test fun fallbackContentOnlyWithoutAssignedNodes() {
        val o = run(rect + """
            var h1 = document.getElementById('h1').shadowRoot, h2 = document.getElementById('h2').shadowRoot;
            print(r(h1.getElementById('fb')) + ' ' + r(h2.getElementById('fb')));
            document.getElementById('h2').firstElementChild.remove();
            print(r(h2.getElementById('fb')));
            document.getElementById('h1').appendChild(document.createElement('b'));
            print(r(h1.getElementById('fb')));
        """, "<div id=h1><template shadowrootmode=open><slot><i id=fb>fall</i></slot></template></div><div id=h2><template shadowrootmode=open><slot><i id=fb>fall</i></slot></template><b>given</b></div>")
        assertEquals("0,1.6,32,16 0,0,0,0", o[0])
        // h2's fallback shows once its only assigned node is gone; h1 gets a node, and its fallback goes
        // h2's fallback shows once its only assigned node is gone (below h1's line); h1 gets a node, and its fallback goes
        assertEquals("0,20.8,32,16", o[1])
        assertEquals("0,0,0,0", o[2])
    }

    @Test fun scopedStylesApplyOnlyInsideTheTree() {
        val o = run(rect + """
            var h = document.getElementById('h'), p = h.shadowRoot.getElementById('p'), lp = document.getElementById('lp');
            print(c(p) + ' ' + c(lp) + ' ' + getComputedStyle(p).fontSize);
        """, "<style>p{color:rgb(1,2,3);font-size:30px}</style><div id=h><template shadowrootmode=open><style>p{color:rgb(9,9,9)} #lp{color:rgb(7,7,7)}</style><p id=p>x</p></template></div><p id=lp>y</p>")
        // the shadow's p has its own tree's rule; the document's p rule (color and font-size) does not reach it; the document's #lp does not exist there
        assertEquals("rgb(9, 9, 9) rgb(1, 2, 3) 16px", o[0])
    }

    @Test fun inheritanceFlowsFromHostIntoTheShadowTree() {
        val o = run(rect + """
            var h = document.getElementById('h'), p = h.shadowRoot.getElementById('p'), q = h.shadowRoot.getElementById('q');
            print(c(p) + ' ' + getComputedStyle(p).fontSize + ' ' + c(q) + ' ' + getComputedStyle(p).getPropertyValue('--gap'));
            print(c(document.getElementById('slotted')));
        """, "<style>#h{color:rgb(10,20,30);font-size:20px;--gap:5px}</style><div id=h><template shadowrootmode=open><style>#q{color:rgb(1,1,1)}</style><p id=p>x</p><p id=q>y</p><slot></slot></template><span id=slotted>z</span></div>")
        assertEquals("rgb(10, 20, 30) 20px rgb(1, 1, 1) 5px", o[0])
        assertEquals("rgb(10, 20, 30)", o[1])
    }

    @Test fun hostRules() {
        val o = run(rect + """
            var h = document.getElementById('h'), k = document.getElementById('k'), x = k.shadowRoot.getElementById('x');
            print([c(h), getComputedStyle(h).display, c(k), getComputedStyle(k).display, c(x)].join(' '));
            k.className = 'dark'; document.getElementById('wrap').className = 'night';
            print([c(h), c(k), c(x)].join(' '));
        """, "<style>#h{color:rgb(200,0,0)}</style><div id=wrap><div id=h><template shadowrootmode=open><style>:host{display:block;color:rgb(0,0,100)} :host(.dark){color:rgb(0,100,0)} :host-context(.night){color:rgb(100,0,100)} :host(.dark) b{color:rgb(0,0,9)}</style><b>t</b></template></div>" +
            "<div id=k><template shadowrootmode=open><style>:host{display:block;color:rgb(0,0,100)} :host(.dark){color:rgb(0,100,0)} :host(.dark) b{color:rgb(0,0,9)} :host-context(.night) b{color:rgb(5,5,5)}</style><b id=x>t</b></template></div></div>")
        // h: the document's #h rule beats :host (outer context wins normal declarations), display from :host; k has no outer rule, so :host decides
        assertEquals("rgb(200, 0, 0) block rgb(0, 0, 100) block rgb(0, 0, 100)", o[0])
        // .dark on k switches to :host(.dark); .night on wrap: h still red (outer wins); k's inner b is inside :host-context(.night) but :host-context only applies to the host here
        // x: `:host(.dark) b` and `:host-context(.night) b` are equally specific, the later rule wins
        assertEquals("rgb(200, 0, 0) rgb(0, 100, 0) rgb(5, 5, 5)", o[1])
    }

    @Test fun slottedPseudoElementAndTheOuterCascade() {
        val o = run(rect + """
            var a = document.getElementById('a'), b = document.getElementById('b'), d = document.getElementById('d');
            print([c(a), c(b), c(d), getComputedStyle(a).fontWeight, getComputedStyle(d).fontWeight].join(' '));
        """, "<style>#b{color:rgb(0,0,1)} #d{font-weight:400 !important}</style><div id=h><template shadowrootmode=open><style>::slotted(*){color:rgb(0,5,0);font-weight:700} ::slotted(.x){color:rgb(0,6,0)} slot::slotted(#b){color:rgb(0,7,0)}</style><slot></slot></template><i id=a class=x>A</i><i id=b>B</i><i id=d>D</i></div>")
        // ::slotted(.x) is more specific than ::slotted(*); the document's #b rule beats any ::slotted rule (outer context wins normal declarations);
        // a document !important declaration also beats the ::slotted(*) font-weight... but for important ones the inner context wins: here the inner has none, so 400 stays
        assertEquals("rgb(0, 6, 0) rgb(0, 0, 1) rgb(0, 5, 0) 700 400", o[0])
    }

    @Test fun importantDeclarationsInvertTheContexts() {
        val o = run(rect, "<style>#a{color:rgb(1,1,1) !important}</style><div id=h><template shadowrootmode=open><style>::slotted(i){color:rgb(2,2,2) !important}</style><slot></slot></template><i id=a>A</i></div>")
        // CSS Cascade 4, "Cascade Context": for important declarations the inner context wins
        assertEquals(emptyList(), o.filter { it.startsWith("Uncaught") })
        val o2 = run("print(getComputedStyle(document.getElementById('a')).color)", "<style>#a{color:rgb(1,1,1) !important}</style><div id=h><template shadowrootmode=open><style>::slotted(i){color:rgb(2,2,2) !important}</style><slot></slot></template><i id=a>A</i></div>")
        assertEquals("rgb(2, 2, 2)", o2[0])
    }

    @Test fun partsAreStyledFromOutside() {
        val o = run(rect + """
            var p = document.getElementById('h').shadowRoot.getElementById('p'), q = document.getElementById('h').shadowRoot.getElementById('q');
            print(c(p) + ' ' + c(q));
        """, "<style>#h::part(label){color:rgb(3,3,3)} #h::part(label other){color:rgb(4,4,4)}</style><div id=h><template shadowrootmode=open><style>#p,#q{color:rgb(8,8,8)}</style><b id=p part='label'>x</b><b id=q part='label other'>y</b></template></div>")
        // outer ::part() rules beat the shadow tree's own rule; two names must both be on the part
        assertEquals("rgb(3, 3, 3) rgb(4, 4, 4)", o[0])
    }

    @Test fun hitTestFindsElementsInsideShadowTrees() {
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style><div id=h><template shadowrootmode=open><button id=b style='display:block;width:100px;height:40px'>go</button><slot></slot></template><a id=l href=/x>link</a></div>", 800.0)
        val hit = { x: Double, y: Double -> app.palladium.engine.paint.HitTest.at(t, { app.palladium.engine.paint.Painter(t, t.layout.measurer, object : app.palladium.engine.paint.PaintHost {}, app.palladium.engine.paint.PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, x, y) }
        assertEquals("b", (hit(10.0, 10.0) as? Element)?.id)
        // the slotted link comes after the block button, in the host's flow
        assertEquals("l", (hit(10.0, 48.0) as? Element)?.id)
    }

    @Test fun changesInsideShadowTreesAndSlotsInvalidateTheLayout() {
        val p = PageRun.page("<!doctype html><html><head><style>body{margin:0}</style></head><body><div id=h><template shadowrootmode=open><style>div{height:10px} .big{height:80px}</style><div id=in></div><slot></slot></template><i id=a style='display:block;height:5px'></i></div></body></html>")
        val h = p.doc.getElementById("h")!!
        fun height() = p.ensureLayout().boxes[h]!!.h
        assertEquals(15.0, height())
        h.shadow!!.children.filterIsInstance<Element>().first { it.id == "in" }.setAttribute("class", "big"); p.dirty = true
        assertEquals(85.0, height(), "a class change inside the shadow tree restyles it")
        p.doc.getElementById("a")!!.setAttribute("style", "display:block;height:50px"); p.dirty = true
        assertEquals(130.0, height(), "a slotted node's style change relays out the host")
        p.doc.getElementById("a")!!.setAttribute("slot", "nowhere"); p.dirty = true
        assertEquals(80.0, height(), "a node no slot takes leaves the flat tree")
        assertNotNull(p.ensureLayout().styles[h])
        assertTrue(p.ensureLayout().styles[p.doc.getElementById("a")!!] == null, "an unassigned light child is not styled (it is not rendered)")
    }
}
