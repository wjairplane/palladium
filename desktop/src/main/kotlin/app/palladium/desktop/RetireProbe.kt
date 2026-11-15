package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.page.Platform
import app.palladium.engine.net.HttpClient

/** Harness: A -> B in one tab, then the retaining path from the old page (still referenced here) to its Realm. RetireProbe <dir with a.html and b.html> */
object RetireProbe {
    @JvmStatic fun main(args: Array<String>) {
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add(msg) } }
        val loaded = java.util.concurrent.atomic.AtomicInteger()
        val tab = Tab(platform, HttpClient(), object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.incrementAndGet() } })
        tab.javascriptEnabled = true
        tab.load("file://${args[0]}/a.html"); while (loaded.get() < 1) Thread.sleep(20)
        Thread.sleep(500)
        val a = tab.page
        tab.load("file://${args[0]}/b.html"); while (loaded.get() < 2) Thread.sleep(20)
        Thread.sleep(500)
        a.detached.await()
        System.gc()
        val path = RefPath.find(listOf("oldPage" to a), { it.javaClass.name.endsWith(".Realm") })
        println("path to Realm: " + (path?.joinToString("\n  ") ?: "none"))
        System.exit(0)
    }
}
