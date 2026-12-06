package app.palladium.engine.page

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.UrlUtil

/**
 * Downloads the stylesheet of every `<link rel=stylesheet>` a script adds to the document and tells the script when it is done, with
 * `load` or `error` on the element, as a task of its own after the inserting code (like [ImageWatcher] for images). Bundlers' preload
 * helpers (Vite's `__vitePreload`, which NYT's route `React.lazy` goes through) insert the route's CSS links and wait for those events
 * before they import the route's module: without them the whole page never renders.
 */
internal class SheetWatcher(private val page: Page, private val post: (() -> Unit) -> Unit, private val dispatch: (Element, String) -> Unit) {
    private val waiting = java.util.WeakHashMap<Element, String>()   // link -> the address it waits for
    private val asked = java.util.WeakHashMap<Element, String>()     // link -> the address it last asked for
    private var requested = 0

    /** The address [link] loads as a stylesheet, or null if it is not a (connected) stylesheet link. */
    private fun sheetUrl(link: Element): String? {
        if (!link.isHtml("link") || !link.isConnected || link.hasAttribute("disabled")) return null
        val rel = (link.getAttribute("rel") ?: "").lowercase().split(' ').filter { it.isNotEmpty() }
        if ("stylesheet" !in rel || "alternate" in rel) return null
        val href = link.getAttribute("href")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return UrlUtil.resolve(page.doc.url, href)
    }

    /** [link] was inserted or its `rel` or `href` changed. */
    fun update(link: Element) {
        val abs = sheetUrl(link) ?: return
        synchronized(this) {
            if (asked[link] == abs) return
            asked[link] = abs
            if (page.sheetState(abs) == 0 && page.cssCache[abs] == null && ++requested > MAX_REQUESTS) return
            waiting[link] = abs
        }
        page.requestSheet(abs)
        if (page.sheetState(abs) != 0) settled(abs)   // it was already here (or settled meanwhile): the event still comes, as a task of its own
    }

    /** Called from the download threads when the sheet at [abs] is loaded or failed. */
    fun settled(abs: String) {
        val ls = synchronized(this) { val l = waiting.entries.filter { it.value == abs }.map { it.key }; l.forEach { waiting.remove(it) }; l }
        if (ls.isEmpty()) return
        post { for (l in ls) dispatch(l, if (page.sheetState(abs) == 1) "load" else "error") }
    }

    private companion object { const val MAX_REQUESTS = 300 }
}
