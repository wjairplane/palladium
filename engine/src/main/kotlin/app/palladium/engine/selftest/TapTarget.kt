package app.palladium.engine.selftest

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.RenderTree
import app.palladium.engine.layout.ReplacedBox
import app.palladium.engine.layout.ReplacedKind
import app.palladium.engine.media.MediaControls
import app.palladium.engine.media.MediaHit
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintHost
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.paint.Painter

data class TapTarget(val node: Node, val x: Double, val y: Double)

/**
 * A layout box may be offset by scrolling or a transform, or absent for an inline.
 * Try its requested point first, then the painted hit regions. Only a fresh hit test
 * can tell whether an overlay obscures the point. Coordinates are viewport CSS px.
 */
fun findTapTarget(
    element: Element, tree: RenderTree, options: PaintOptions, fx: Double, fy: Double,
    initial: Pair<Double, Double>?, hit: (Double, Double) -> Node?
): TapTarget? {
    fun probe(x: Double, y: Double): TapTarget? {
        if (!(x >= 0 && x < options.viewportW && y >= 0 && y < options.viewportH)) return null
        val node = hit(x, y) ?: return null
        return if (element.flatContains(node)) TapTarget(node, x, y) else null
    }
    initial?.let { (x, y) -> probe(x, y)?.let { return it } }
    val points = linkedSetOf<Pair<Double, Double>>()
    val trace = HitGfx(0.0, 0.0)
    trace.intoFrames = false
    trace.trace = { target, x, y, w, h, _ ->
        if (points.size < 5 && target is Node && element.flatContains(target) && w > 0 && h > 0) {
            val point = (x + w * fx) to (y + h * fy)
            if (point != initial) points.add(point)
            // Partially covered buttons can have an exposed edge. Keep explicit media-control coordinates exact.
            if (fx == 0.5 && fy == 0.5 && target === element) {
                points.add((x + w * 0.25) to (y + h * 0.5))
                points.add((x + w * 0.75) to (y + h * 0.5))
            }
        }
    }
    // Inspect the displayed layout only. No synchronous relayout, image loading or media creation.
    Painter(tree, tree.layout.measurer, object : PaintHost {}, options).also { it.cullMargin = 0.0 }.paint(trace)
    for ((x, y) in points) probe(x, y)?.let { return it }
    return null
}

/** Find a visible native Play control. A hit on the media element alone could be the seek bar. */
fun findMediaPlayTarget(
    box: ReplacedBox, boxX: Double, boxY: Double, options: PaintOptions,
    hit: (Double, Double) -> MediaHit?
): TapTarget? {
    val element = box.element ?: return null
    if (!element.hasAttribute("controls")) return null
    val audio = box.kind == ReplacedKind.AUDIO
    if (!audio && box.kind != ReplacedKind.VIDEO) return null
    val w = box.contentW
    val h = box.contentH
    val cx = boxX + box.bl + box.pl
    val cy = boxY + box.bt + box.pt
    fun probe(control: MediaControls.Rect): TapTarget? {
        val left = maxOf(0.0, cx, cx + control.x)
        val top = maxOf(0.0, cy, cy + control.y)
        val right = minOf(options.viewportW, cx + w, cx + control.x + control.w)
        val bottom = minOf(options.viewportH, cy + h, cy + control.y + control.h)
        if (left >= right || top >= bottom) return null
        val x = (left + right) / 2
        val y = (top + bottom) / 2
        val target = hit(x, y) ?: return null
        return if (target.element === element && target.kind == MediaControls.Kind.PLAY) TapTarget(element, x, y) else null
    }
    if (!audio) probe(MediaControls.videoPlayOverlay(w, h))?.let { return it }
    return probe(MediaControls.layout(w, h, audio).play)
}
