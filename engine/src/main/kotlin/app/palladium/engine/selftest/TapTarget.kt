package app.palladium.engine.selftest

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.RenderTree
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
