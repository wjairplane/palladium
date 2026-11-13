package app.palladium.engine.layout

class FloatRect(val x: Double, val y: Double, val w: Double, val h: Double, val left: Boolean, val box: Box)

/** Float state of one block formatting context; coordinates are in the BFC root's content-box space. */
class FloatCtx {
    // most block formatting contexts never see a float: no list until one is placed
    private var list: ArrayList<FloatRect>? = null
    val floats: List<FloatRect> get() = list ?: emptyList()
    fun isEmpty() = floats.isEmpty()

    /** Left edge available (>= base) for a band [y, y+h). */
    fun leftEdge(y: Double, h: Double, base: Double): Double {
        var e = base
        for (f in floats) if (f.left && f.y < y + h && f.y + f.h > y) e = maxOf(e, f.x + f.w)
        return e
    }
    fun rightEdge(y: Double, h: Double, base: Double): Double {
        var e = base
        for (f in floats) if (!f.left && f.y < y + h && f.y + f.h > y) e = minOf(e, f.x)
        return e
    }
    fun bottom(): Double = floats.maxOfOrNull { it.y + it.h } ?: 0.0
    fun clearY(clear: String): Double {
        var y = 0.0
        for (f in floats) if (clear == "both" || (clear == "left" && f.left) || (clear == "right" && !f.left) || (clear == "inline-start" && f.left) || (clear == "inline-end" && !f.left)) y = maxOf(y, f.y + f.h)
        return y
    }
    /** Next y > [y] where a float edge ends (to retry placement lower). */
    fun nextEdge(y: Double): Double? = floats.filter { it.y + it.h > y }.minOfOrNull { it.y + it.h }

    /** Place a float of margin-box size (w,h) with minimum top [minY] inside [leftBase, rightBase]. */
    fun place(w: Double, h: Double, left: Boolean, minY: Double, leftBase: Double, rightBase: Double, box: Box): FloatRect {
        var y = minY
        // CSS: a float's top may not be higher than any earlier float's top
        for (f in floats) y = maxOf(y, f.y)
        while (true) {
            val l = leftEdge(y, h, leftBase); val r = rightEdge(y, h, rightBase)
            if (r - l >= w - 0.01 || (floats.none { it.y < y + h && it.y + it.h > y })) {
                val x = if (left) l else r - w
                val fr = FloatRect(x, y, w, h, left, box); (list ?: ArrayList<FloatRect>().also { list = it }).add(fr); return fr
            }
            y = nextEdge(y) ?: (y + 1)
        }
    }
}
