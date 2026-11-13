package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Taps four kinds of element on a live page (JavaScript on, as in the app) and says what each tap did and how long it took:
 * an in-article link, a section heading, an image link and a footer link. Usage: TapProbe <url> [width]
 */
object TapProbe {
    @JvmStatic fun main(args: Array<String>) {
        val url = args.getOrNull(0) ?: "https://en.m.wikipedia.org/wiki/Cat"
        val dw = args.getOrNull(1)?.toDouble() ?: 800.0
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add(msg) } }
        for (kind in listOf("article link", "section heading", "image link", "footer link")) {
            val events = LinkedBlockingQueue<String>()
            val loaded = CountDownLatch(1)
            val tab = Tab(platform, HttpClient(), object : TabListener {
                override fun onLoadStarted(tab: Tab, url: String) { events.add("load $url") }
                override fun onLoadFinished(tab: Tab) { loaded.countDown() }
                override fun onOpenInNewTab(tab: Tab, url: String) { events.add("new tab $url") }
                override fun onDownload(tab: Tab, url: String, mime: String, disposition: String?) { events.add("download $url") }
                override fun onExternalUrl(tab: Tab, url: String) { events.add("external $url") }
            })
            tab.javascriptEnabled = true; tab.deviceWidth = dw; tab.deviceHeight = 800.0
            tab.load(url); loaded.await(120, TimeUnit.SECONDS); Thread.sleep(4000)
            tab.page.ensureLayout()
            fun cls(e: Element, c: String) = (e.getAttribute("class") ?: "").split(' ').contains(c)
            val all = tab.page.doc.documentElement!!.descendants().toList()
            val picks = linkedMapOf<String, Element?>(
                "article link" to all.firstOrNull { it.localName == "a" && (it.getAttribute("href") ?: "").contains("/wiki/") && generateSequence(it.parent) { p -> p.parent }.any { p -> p is Element && p.localName == "p" } },
                "section heading" to all.firstOrNull { it.localName == "h2" && it.getAttribute("id") != null },
                "image link" to all.firstOrNull { it.localName == "a" && (cls(it, "mw-file-description") || cls(it, "image")) },
                "footer link" to all.lastOrNull { it.localName == "a" && (it.getAttribute("href") ?: "").isNotEmpty() && generateSequence(it.parent) { p -> p.parent }.any { p -> p is Element && p.localName == "footer" } })
            for ((name, el) in picks.filterKeys { it == kind }) {
                if (el == null) { println("$name: no such element on this page"); continue }
                events.clear(); logs.clear()
                val answer = LinkedBlockingQueue<Boolean>()
                val href = el.getAttribute("href")
                val v0 = tab.page.doc.renderVersion
                val t0 = System.nanoTime()
                tab.click(el) { answer.add(it) }
                val handled = answer.poll(8, TimeUnit.SECONDS)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val ev = events.poll(if (handled == true) 1500 else 100, TimeUnit.MILLISECONDS)
                println("$name <${el.localName} href=$href>: answered ${handled} after $ms ms, event=${ev ?: "none"}, dom changed=${tab.page.doc.renderVersion != v0}; log: ${logs.filter { it.contains("js:") }.take(3)}")
                }

        tab.close() }
        System.exit(0)
    }
}
