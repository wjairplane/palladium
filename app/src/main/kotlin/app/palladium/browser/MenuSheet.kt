package app.palladium.browser

import android.content.Intent
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout

/** The ⋮ menu as a bottom sheet (design: Menu). View source and Stop page scripts sit under Find in page. */
object MenuSheet {
    fun show(a: MainActivity) {
        val t = a.current
        val p = a.palette()
        Sheet(a, p) { col, sheet ->
            val ui = a.ui
            // top row: Forward, Bookmark, Share, Reload (Stop while loading)
            val top = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(10)) }
            fun topBtn(res: Int, desc: String, tint: Int, enabled: Boolean = true, onClick: () -> Unit) {
                val b = ui.iconBtn(res, desc, tint, p, 22, 52, 52)
                b.alpha = if (enabled) 1f else 0.35f
                if (enabled) b.setOnClickListener { sheet.dismiss { onClick() } } else b.isEnabled = false
                top.addView(b, LinearLayout.LayoutParams(0, ui.dp(52), 1f))
            }
            val bookmarked = t != null && a.store.isBookmarked(t.url)
            topBtn(R.drawable.ic_forward, "Forward", p.icon, t?.canGoForward == true) { t?.forward() }
            topBtn(if (bookmarked) R.drawable.ic_star_filled else R.drawable.ic_star, if (bookmarked) "Remove bookmark" else "Bookmark this page", if (bookmarked) p.accentText else p.icon, t != null && !t.url.startsWith("about:")) {
                t?.let { if (a.store.isBookmarked(it.url)) a.store.removeBookmark(it.url) else a.store.addBookmark(it.url, it.title); a.toast(if (a.store.isBookmarked(it.url)) "Bookmarked" else "Bookmark removed") }
            }
            topBtn(R.drawable.ic_share, "Share", p.icon, t != null && !t.url.startsWith("about:")) {
                t?.let { a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, it.url).putExtra(Intent.EXTRA_SUBJECT, it.title), "Share")) }
            }
            val loading = t?.loading == true
            topBtn(if (loading) R.drawable.ic_close else R.drawable.ic_reload, if (loading) "Stop" else "Reload", p.icon, t != null) { t?.let { if (it.loading) it.stop() else it.reload() } }
            col.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            col.addView(ui.divider(p.divider))
            col.addView(ui.vspace(6))

            fun item(label: String, onClick: () -> Unit) = sheet.row(col, label) { sheet.dismiss { onClick() } }
            item("New tab") { a.newTab(a.store.homePage) }
            item("New private tab") { a.newTab(null, private = true) }
            item("History") { a.showHistory() }
            item("Bookmarks") { a.showBookmarks() }
            item("Downloads") { a.showDownloads() }
            item("Find in page") { a.openFind() }
            item("View source") { t?.let { a.viewSource(it) } }
            if (t?.scriptsBusy == true) item("Stop page scripts") { t.stopScripts(); a.toast("Page scripts stopped") }
            col.addView(ui.divider(p.divider, 6))
            sheet.switchRow(col, "Desktop site", null, a.store.desktopMode) { a.setDesktopSite(it) }
            sheet.switchRow(col, "Dark pages", null, a.store.darkMode) { a.setDarkPages(it) }
            sheet.switchRow(col, "JavaScript", "experimental", a.store.javascript) { a.setJavascript(it) }
            col.addView(ui.divider(p.divider, 6))
            item("Settings") { a.showSettings() }
        }.show()
    }
}
