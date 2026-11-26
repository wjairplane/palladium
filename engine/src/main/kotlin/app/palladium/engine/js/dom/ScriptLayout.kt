package app.palladium.engine.js.dom

import app.palladium.engine.css.Env
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.RenderTree

/** Delivery of page-level changes to script; always called on the script thread (inside its realm). */
interface ScriptLayoutEvents {
    /** The page scrolled: fire `scroll`, re-check intersections. */
    fun scrolled()
    /** Viewport, colour scheme or pixel ratio may have changed: `resize`, media query `change`, observers. */
    fun environmentChanged()
    /** These overflow boxes were scrolled (by the user or a script): `scroll` at each, re-check intersections. */
    fun boxesScrolled(boxes: List<Element>)
}

/** What scripts need from the page's layout: an up-to-date tree on demand, the environment, scrolling and hit testing. */
interface ScriptLayout {
    /** Style and layout, brought up to date first if the DOM or styles changed since the last pass (forced layout); null if the page has none. */
    fun tree(): RenderTree?
    /** The environment the page is styled with (viewport in CSS px, colour scheme, pixel ratio): the one `@media` rules see. */
    fun env(): Env
    /** The screen in CSS px (`screen.width`, `device-width`). */
    val screenWidth: Double
    val screenHeight: Double
    val scrollX: Double
    val scrollY: Double
    /** Scroll the page (clamped); the host moves its view and scripts get a `scroll` event. */
    fun scrollTo(x: Double, y: Double)
    /** Largest page scroll offsets (x, y). */
    fun scrollRange(): Pair<Double, Double>
    /** Repaint without relayout (an overflow container was scrolled). */
    fun invalidate()
    /** An overflow box's scroll offset changed: its `scroll` event follows after the current task. */
    fun boxScrolled(e: Element)
    /** Topmost node at viewport point (x, y), or null. */
    fun hitTest(x: Double, y: Double): Node?
    /** Run [task] on the script thread after the current one finishes. */
    fun post(task: () -> Unit)
    var events: ScriptLayoutEvents?
}

/** No layout available (headless use of the DOM bindings): geometry reads give zeros, `matchMedia` uses a plain 800x600 screen. */
object NoLayout : ScriptLayout {
    private val e = Env(800.0, 600.0)
    override fun tree(): RenderTree? = null
    override fun env() = e
    override val screenWidth get() = 800.0
    override val screenHeight get() = 600.0
    override val scrollX get() = 0.0
    override val scrollY get() = 0.0
    override fun scrollTo(x: Double, y: Double) {}
    override fun scrollRange() = 0.0 to 0.0
    override fun invalidate() {}
    override fun boxScrolled(e: Element) {}
    override fun hitTest(x: Double, y: Double): Node? = null
    override fun post(task: () -> Unit) {}
    /**
     * NoLayout is one process-wide object shared by every worker realm (and every headless install): it must keep nothing. It used to store
     * the listener the installing realm handed it, so the last worker's host, realm and (through its log lambda) Page stayed reachable from
     * this static after the page had gone (NOTES-memory.md, 2026-11-26).
     */
    override var events: ScriptLayoutEvents?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}
}
