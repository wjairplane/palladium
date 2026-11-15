package app.palladium.engine.font

import app.palladium.engine.font.FontFaceDef.Style

/**
 * CSS Fonts 4 section 5.2 (font matching): from the faces of one family, the composite face (all faces sharing the winner's
 * descriptors; their unicode-ranges are alternatives) that fits the requested stretch, style and weight, in that order.
 */
object FontMatcher {
    fun best(faces: List<FontFaceDef>, weight: Double, italic: Boolean, stretch: Double): List<FontFaceDef> {
        if (faces.isEmpty()) return faces
        var c = faces
        // font-stretch: the closest narrower (for <= 100%) or wider, then the other side
        c = keepBest(c) { f -> stretchRank(f, stretch) }
        // font-style: italic wants italic, oblique, normal; normal wants normal, oblique, italic
        c = keepBest(c) { f ->
            val order = if (italic) listOf(Style.ITALIC, Style.OBLIQUE, Style.NORMAL) else listOf(Style.NORMAL, Style.OBLIQUE, Style.ITALIC)
            order.indexOf(f.style).toDouble()
        }
        c = keepBest(c) { f -> weightRank(f, weight) }
        val win = c.first()
        return c.filter { it.sameCaps(win) }
    }

    private inline fun keepBest(c: List<FontFaceDef>, rank: (FontFaceDef) -> Double): List<FontFaceDef> {
        if (c.size == 1) return c
        var best = Double.MAX_VALUE
        for (f in c) { val r = rank(f); if (r < best) best = r }
        return c.filter { rank(it) == best }
    }

    private fun stretchRank(f: FontFaceDef, want: Double): Double {
        if (want >= f.stretchMin && want <= f.stretchMax) return 0.0
        return if (want <= 100) {
            if (f.stretchMax < want) 1.0 + (want - f.stretchMax) else 1000.0 + (f.stretchMin - want)
        } else {
            if (f.stretchMin > want) 1.0 + (f.stretchMin - want) else 1000.0 + (want - f.stretchMax)
        }
    }

    /** Lower is better. Within the requested range 0; otherwise by the order the specification gives for the weight. */
    fun weightRank(f: FontFaceDef, w: Double): Double {
        if (w >= f.weightMin && w <= f.weightMax) return 0.0
        val above = f.weightMin > w   // the face lies wholly above the request
        return when {
            w in 400.0..500.0 -> when {
                above && f.weightMin <= 500 -> 1.0 + (f.weightMin - w)      // up to 500 first
                !above -> 1000.0 + (w - f.weightMax)                       // then lighter, closest first
                else -> 2000.0 + (f.weightMin - 500)                       // then heavier than 500
            }
            w < 400 -> if (!above) 1.0 + (w - f.weightMax) else 1000.0 + (f.weightMin - w)
            else -> if (above) 1.0 + (f.weightMin - w) else 1000.0 + (w - f.weightMax)
        }
    }
}
