package app.palladium.engine.page

import app.palladium.engine.dom.Element

/**
 * Starts the download of every `<img>` a script creates or changes (even one nobody lays out: `new Image().src = ...`) and tells the
 * script when it is done, with `load` or `error` on the element, as a task of its own after the code that set it, like a browser.
 * Sites wait on those events to reveal an image or to drop the placeholder they stacked over it.
 */
internal class ImageWatcher(private val page: Page, private val post: (() -> Unit) -> Unit, private val dispatch: (Element, String) -> Unit) {
    private val waiting = java.util.WeakHashMap<Element, String>()   // img -> the address it waits for
    private val asked = java.util.WeakHashMap<Element, String>()     // img -> the address it last asked for
    private var requested = 0

    /** [img]'s source may have changed. [force]: the script set it (the event comes again even for the same address); else only a new address counts. */
    fun update(img: Element, force: Boolean) {
        val c = page.imageChoice(img)
        if (c == null) { synchronized(this) { waiting.remove(img); asked.remove(img) }; return }
        synchronized(this) {
            if (!force && asked[img] == c.url) return
            asked[img] = c.url
        }
        if (page.imageState(c.url) == 0) {
            if (page.images[c.url] == null && ++requested > MAX_REQUESTS) return   // a page that creates thousands of images doesn't get thousands of downloads
            synchronized(this) { waiting[img] = c.url }
            page.requestImage(c.url)
        } else {
            synchronized(this) { waiting.remove(img) }
            post { fire(img, c.url) }   // already here: the event still comes as a task of its own, as for a cached image
        }
    }

    /** The document's images that are still on their way when the scripts start: their `load` comes when they settle. */
    fun watchDocument() {
        val root = page.doc.documentElement ?: return
        for (e in root.descendants()) if (e.isHtml("img")) page.imageChoice(e)?.let { c -> synchronized(this) { asked[e] = c.url; if (page.imageState(c.url) == 0) waiting[e] = c.url } }
    }

    /** Called from the download threads when [url] is decoded or failed. */
    fun settled(url: String) {
        val es = synchronized(this) { val l = waiting.entries.filter { it.value == url }.map { it.key }; l.forEach { waiting.remove(it) }; l }
        if (es.isEmpty()) return
        post { for (e in es) fire(e, url) }
    }

    private fun fire(e: Element, url: String) {
        if (page.imageChoice(e)?.url != url) return   // it asks for another image meanwhile
        dispatch(e, if (page.imageState(url) == 1) "load" else "error")
    }

    private companion object { const val MAX_REQUESTS = 400 }
}
