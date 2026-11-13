package app.palladium.desktop

import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Page
import java.lang.ref.WeakReference

/** Loads a small scripted page N times in bare Pages, shuts each down, and prints the reference chain that still holds the last one (see [RefPath]). */
object ReleaseProbe {
    @JvmStatic fun main(args: Array<String>) {
        val html = "<!doctype html><title>t</title><body><p id=a>hello</p><script>for (var ch of 'abc'); for (var m of 'a1'.matchAll(/\\d/g)); document.getElementById('a').addEventListener('click', function () {});</script>"
        var last: WeakReference<Page>? = null
        repeat(3) { val p = Page(AwtPlatform, HttpClient()).also { it.javascriptEnabled = true }; p.loadHtml(html, "https://example.test/"); p.ensureLayout(); p.shutdown(); last = WeakReference(p) }
        repeat(5) { System.gc(); Thread.sleep(100) }
        val l = last!!
        println(if (l.get() == null) "collected" else "still reachable")
        val tgt = l.get() ?: return
        println(RefPath.find(emptyList(), { it === tgt })?.joinToString("\n  ") ?: "no path")
        System.exit(0)
    }
}
