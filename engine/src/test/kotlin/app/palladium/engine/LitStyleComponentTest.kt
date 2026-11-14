package app.palladium.engine

import app.palladium.engine.layout.FontSpec
import app.palladium.engine.paint.Gfx
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A small component written the way Lit writes them (a class extending HTMLElement, `attachShadow` in the constructor, styles from `new CSSStyleSheet()` +
 * `replaceSync` adopted through `adoptedStyleSheets`, a template cloned into the shadow root, a `<slot>`, an event fired from inside with `composed: true`),
 * run end to end through script, style, layout, painting and events. Expected geometry and colours come from CSS Scoping / CSS Cascade by hand: with
 * `body{margin:0}`, a block host with 10 px padding, the title block at (10, 10), the slotted paragraph right below it at x = 10.
 */
class LitStyleComponentTest {
    private val body = """
        <style>
          body { margin: 0 }
          div, p { margin: 0 }
          div { color: rgb(255, 0, 0) }                  /* must not leak into the shadow tree */
          p { font-size: 20px }                           /* applies to the slotted paragraph: it lives in the document */
          .title { color: rgb(255, 0, 0) }                /* the shadow tree has a .title of its own */
        </style>
        <x-card id=card><p id=slotted>body text</p></x-card>
        <p id=after>after</p>
    """
    private val script = """
        const sheetCache = new Map();
        const css = (strings) => { const text = strings.join(''); let s = sheetCache.get(text); if (!s) { s = new CSSStyleSheet(); s.replaceSync(text); sheetCache.set(text, s); } return s; };
        class XCard extends HTMLElement {
          static styles = css`
            :host { display: block; padding: 10px; color: rgb(10, 20, 30) }
            .title { font-weight: bold; height: 24px }
            ::slotted(p) { color: rgb(0, 128, 0) }
            button { color: rgb(1, 2, 3) }
          `;
          constructor() {
            super();
            this.renderRoot = this.shadowRoot ?? this.attachShadow({mode: 'open'});
            this.renderRoot.adoptedStyleSheets = [XCard.styles];
            const t = document.createElement('template');
            t.innerHTML = '<div class="title" part="title">Title</div><slot></slot><button id=go>Go</button>';
            this.renderRoot.appendChild(document.importNode(t.content, true));
            this.renderRoot.getElementById('go').addEventListener('click', () => this.dispatchEvent(new CustomEvent('card-go', {detail: 7, bubbles: true, composed: true})));
          }
          connectedCallback() { this.setAttribute('ready', ''); }
        }
        customElements.define('x-card', XCard);
        window.events = [];
        document.addEventListener('card-go', (e) => events.push('doc:' + e.target.id + ':' + e.detail));
        document.getElementById('card').addEventListener('card-go', (e) => events.push('host:' + e.target.id + ':' + e.composedPath().length));
    """

    private val page get() = "<!doctype html><html><head></head><body>$body<script>$script</script></body></html>"

    @Test fun layoutAndScopedStyleAtTheSlot() {
        val g = PageRun.lines("""
            var card = document.getElementById('card'), sr = card.shadowRoot;
            var title = sr.querySelector('.title'), sl = document.getElementById('slotted'), after = document.getElementById('after');
            function r(e) { var b = e.getBoundingClientRect(); return [b.left, b.top, b.width, b.height].map(function (v) { return Math.round(v * 10) / 10; }).join(','); }
            print(card.hasAttribute('ready') + ' ' + (card.shadowRoot === card.renderRoot) + ' ' + sr.adoptedStyleSheets.length);
            print(r(title) + ' ' + r(sl));
            print(getComputedStyle(title).color + ' ' + getComputedStyle(sl).color + ' ' + getComputedStyle(sl).fontSize + ' ' + getComputedStyle(card).display);
            print(getComputedStyle(sr.getElementById('go')).color + ' ' + getComputedStyle(after).color + ' ' + (after.getBoundingClientRect().top === card.getBoundingClientRect().bottom));
        """, body + "<script>$script</script>")
        assertEquals("true true 1", g[0])
        // host content box starts at (10, 10) in a 980 px page: the title block is 24 px high and 960 wide, the slotted 20 px paragraph (line 1.2 x 20 = 24) sits right below it
        assertEquals("10,10,960,24 10,34,960,24", g[1])
        // the document's `div` and `.title` colour rules do not reach the shadow tree (the title inherits the host's colour); ::slotted(p) colours the slotted p, the document's p rule sizes it
        assertEquals("rgb(10, 20, 30) rgb(0, 128, 0) 20px block", g[2])
        assertEquals("rgb(1, 2, 3) rgb(0, 0, 0) true", g[3])
    }

    @Test fun eventFromInsideReachesTheDocumentWithTheHostAsTarget() {
        val o = PageRun.lines("""
            document.getElementById('card').shadowRoot.getElementById('go').click();
            print(events.join(' '));
        """, body + "<script>$script</script>")
        // the host's own listener (at target) sees the path card, body, html, document, window; the document sees the host as the target (retargeted) and the detail
        assertEquals("host:card:5 doc:card:7", o[0])
    }

    @Test fun paintDrawsShadowAndSlottedTextInOrder() {
        val p = PageRun.page(page)
        val tree = p.ensureLayout()
        data class Run(val text: String, val x: Double, val y: Double, val color: Int)
        val runs = ArrayList<Run>()
        // text runs in page coordinates: the painter positions boxes with translate (no scaling or rotation in this page)
        val gfx = object : Gfx by HitGfx(-1.0, -1.0) {
            private val stack = ArrayList<DoubleArray>(); private var t = doubleArrayOf(0.0, 0.0)
            override fun save() { stack.add(t.copyOf()) }
            override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) = save()
            override fun restore() { if (stack.isNotEmpty()) t = stack.removeAt(stack.size - 1) }
            override fun translate(dx: Double, dy: Double) { t = doubleArrayOf(t[0] + dx, t[1] + dy) }
            override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) { t = doubleArrayOf(t[0] + e, t[1] + f) }
            override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { runs.add(Run(text, t[0] + x, t[1] + baselineY, color)) }
        }
        p.paintTree(tree, gfx, PaintOptions(0.0, 0.0, p.layoutWidth, 600.0))
        val title = runs.first { it.text == "Title" }; val body = runs.first { it.text == "body text" }
        assertEquals(10.0, title.x); assertEquals(10.0, body.x)
        assertEquals(0xFF0A141E.toInt(), title.color); assertEquals(0xFF008000.toInt(), body.color)
        assertTrue(title.y < body.y, "the title is painted above the slotted paragraph")
        assertTrue(runs.indexOf(title) < runs.indexOf(body) && runs.indexOf(body) < runs.indexOf(runs.first { it.text == "Go" }) && runs.indexOf(runs.first { it.text == "Go" }) < runs.indexOf(runs.first { it.text == "after" }), "document order of the flat tree: title, slotted, button, then the paragraph after the host")
    }
}
