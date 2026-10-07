package app.palladium.desktop

import app.palladium.engine.layout.*
import app.palladium.engine.net.*
import app.palladium.engine.page.*

/** Debug: print the box tree (up to depth) for a URL. */
object Dump {
    @JvmStatic fun main(args: Array<String>) {
        val page = Page(AwtPlatform, HttpClient())
        page.deviceWidth = 412.0; page.deviceHeight = 900.0
        page.load(args[0])
        val t = page.layout()
        val maxDepth = args.getOrNull(1)?.toInt() ?: 6
        fun dump(b: Box, d: Int) {
            if (d > maxDepth) return
            val e = b.element
            val label = if (e != null) e.localName + (if (e.id.isNotEmpty()) "#" + e.id else "") + (if (e.className.isNotEmpty()) "." + e.className.split(' ').take(2).joinToString(".") else "") else b.javaClass.simpleName
            println("  ".repeat(d) + "$label [${b.style.display}/${b.style.position}] x=${"%.0f".format(b.x)} y=${"%.0f".format(b.y)} w=${"%.0f".format(b.w)} h=${"%.0f".format(b.h)} ov=${b.style.overflowX}/${b.style.overflowY} hspec=${b.style.raw["height"]} min=${b.style.raw["min-height"]}")
            for (c in b.children) dump(c, d + 1)
        }
        dump(t.root!!, 0)
        page.shutdown()
    }
}
