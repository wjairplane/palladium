package app.palladium.browser

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.palladium.engine.page.Profiler

private val appVersionLabel = buildString {
    append("Version ${BuildConfig.VERSION_NAME}")
    if (BuildConfig.BUILD_NUMBER.isNotEmpty()) append(" · Build #${BuildConfig.BUILD_NUMBER}")
    append(" · Apache 2.0")
}

/** A full-screen page on the grouped background: a back arrow, a title (and an optional text action) over a scrolling column. */
class Scaffold(val a: MainActivity, val p: Palette, title: String, action: Pair<String, () -> Unit>? = null) {
    val ui = a.ui
    val view = FrameLayout(a).apply { setBackgroundColor(p.bg2); isClickable = true }
    val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    init {
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(8)) }
        head.addView(ui.iconBtn(R.drawable.ic_back, "Back", p.icon, p).apply { setOnClickListener { a.popScreen() } })
        head.addView(ui.text(title, 22f, 600, p.ink).apply { setPadding(ui.dp(6), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) head.addView(ui.text(action.first, 15f, 600, p.accentText).apply {
            gravity = Gravity.CENTER; minimumHeight = ui.dp(44); minimumWidth = ui.dp(44); setPadding(ui.dp(12), 0, ui.dp(12), 0)
            background = ui.ripple(null, ui.rippleColor(p), 22f); isClickable = true; setOnClickListener { action.second() }
        })
        root.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
        column.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24))
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        view.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
    fun show() = a.pushScreen(view, { p })

    // ---- grouped cards (design: Settings)
    fun groupLabel(text: String, first: Boolean = false) = column.addView(ui.text(text, 13f, 600, p.icon).apply { setPadding(ui.dp(8), ui.dp(if (first) 8 else 14), ui.dp(8), ui.dp(4)) })
    fun card(): LinearLayout {
        val c = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = ui.round(p.card, 18f); clipToOutline = true }
        column.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return c
    }
    private fun rowBase(card: LinearLayout): LinearLayout {
        if (card.childCount > 0) card.addView(ui.divider(p.divider))
        val r = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ui.dp(48)
            setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(10)); background = ui.ripple(null, ui.rippleColor(p)); isClickable = true
        }
        card.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return r
    }
    /** A tappable row: title and an optional muted line under it. Returns the muted line so a picker can update it. */
    fun navRow(card: LinearLayout, title: String, sub: String?, onClick: () -> Unit): TextView {
        val r = rowBase(card)
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        col.addView(ui.text(title, 16f, 400, p.ink))
        val s = ui.text(sub ?: "", 13f, 400, p.muted).apply { setPadding(0, ui.dp(2), 0, 0); visibility = if (sub == null) View.GONE else View.VISIBLE }
        col.addView(s)
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.setOnClickListener { onClick() }
        return s
    }
    fun switchRow(card: LinearLayout, title: String, sub: String?, on: Boolean, onChange: (Boolean) -> Unit): SwitchView {
        val r = rowBase(card)
        val sw = SwitchView(a, p).also { it.set(on, false) }
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        col.addView(ui.text(title, 16f, 400, p.ink))
        if (sub != null) col.addView(ui.text(sub, 13f, 400, p.muted).apply { setPadding(0, ui.dp(2), 0, 0) })
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = ui.dp(12) })
        r.setOnClickListener { sw.set(!sw.checked); onChange(sw.checked) }
        r.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Switch"; info.isCheckable = true; info.isChecked = sw.checked
                info.text = title + (if (sub != null) ", $sub" else "")
            }
        }
        return sw
    }
}

/** Settings as a full screen with grouped cards (design: Settings). */
object SettingsScreen {
    val engines = listOf("DuckDuckGo (HTML)" to "https://html.duckduckgo.com/html/?q=%s", "DuckDuckGo Lite" to "https://lite.duckduckgo.com/lite/?q=%s", "Google" to "https://www.google.com/search?q=%s", "Bing" to "https://www.bing.com/search?q=%s", "Wikipedia" to "https://en.m.wikipedia.org/w/index.php?search=%s", "Startpage" to "https://www.startpage.com/do/search?q=%s")
    const val GITHUB_URL = "https://github.com/wjairplane/palladium"

    fun homeLabel(home: String) = if (home == "about:home") "New tab page" else UrlDisplay.split(home).text

    private var engineSubRef: TextView? = null
    private var homeSubRef: TextView? = null

    fun show(a: MainActivity) {
        val p = a.palette()
        val s = Scaffold(a, p, "Settings")
        val st = a.store

        s.groupLabel("General", first = true)
        val general = s.card()
        engineSubRef = s.navRow(general, "Search engine", engines.firstOrNull { it.second == st.searchEngine }?.first ?: "Custom") {
            val sel = engines.indexOfFirst { it.second == st.searchEngine }
            Sheet.picker(a, p, "Search engine", engines.map { it.first to null }, sel) { i ->
                st.searchEngine = engines[i].second; for (t in a.tabs) t.searchTemplate = st.searchEngine
                a.toast("Search engine: ${engines[i].first}")
                engineSubRef?.text = engines[i].first
            }
        }
        homeSubRef = s.navRow(general, "Home page", homeLabel(st.homePage)) { pickHome(a, p) }

        s.groupLabel("Pages")
        val pages = s.card()
        s.switchRow(pages, "JavaScript", "Experimental. Some sites need it; pages load faster without.", st.javascript) { a.setJavascript(it) }
        s.switchRow(pages, "Dark pages", null, st.darkMode) { a.setDarkPages(it) }
        s.switchRow(pages, "Desktop site by default", null, st.desktopMode) { a.setDesktopSite(it) }

        s.groupLabel("Privacy")
        val privacy = s.card()
        s.navRow(privacy, "Clear cookies and site data", null) {
            AlertDialog.Builder(a).setTitle("Clear cookies and site data?").setMessage("You will be signed out of websites.")
                .setPositiveButton("Clear") { _, _ -> a.clearCookies(); a.toast("Cookies and site data cleared") }.setNegativeButton("Cancel", null).show()
        }
        s.navRow(privacy, "Clear cache", null) { a.http.clearCache(); a.toast("Cache cleared") }

        s.groupLabel("About")
        val about = s.card()
        s.navRow(about, "Palladium", appVersionLabel) { AboutScreen.show(a) }
        s.navRow(about, "Source code on GitHub", null) { a.popScreen(); a.newTab(GITHUB_URL) }

        if (BuildConfig.DEV_TOOLS) {
            s.groupLabel("Debug")
            val dbg = s.card()
            s.navRow(dbg, "Self-test", "Runs the shipped test plan (about 20 minutes)") { a.popScreen(); a.startSelfTest() }
            s.navRow(dbg, "Last self-test report", null) { SelfTestUi.showLast(a) }
            s.navRow(dbg, "Diagnostics log", null) { CrashReporter.show(a, "Diagnostics log", a.platform.recentLog().ifEmpty { "(empty)" }) }
            s.switchRow(dbg, "Profile slow loads", "Writes slow page loads to the diagnostics log", st.profiler) { st.profiler = it; Profiler.enabled = it }
        }
        s.show()
    }

    private fun pickHome(a: MainActivity, p: Palette) {
        val st = a.store
        val cur = a.current?.url?.takeIf { !it.startsWith("about:") }
        val custom = st.homePage != "about:home"
        val options = listOf(
            "New tab page" to null,
            "Current page" to (cur?.let { UrlDisplay.split(it).text } ?: "Open a page first"),
            "Custom address" to (if (custom) UrlDisplay.split(st.homePage).text else null),
        )
        Sheet.picker(a, p, "Home page", options, if (custom) 2 else 0) { i ->
            when (i) {
                0 -> st.homePage = "about:home"
                1 -> if (cur != null) st.homePage = cur else a.toast("Open a page first")
                2 -> {
                    val et = EditText(a).apply { hint = "https://example.com"; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; if (custom) setText(st.homePage) }
                    val box = FrameLayout(a).apply { setPadding(a.ui.dp(20), a.ui.dp(8), a.ui.dp(20), 0); addView(et) }
                    AlertDialog.Builder(a).setTitle("Home page").setView(box).setPositiveButton("Save") { _, _ ->
                        val raw = et.text.toString().trim()
                        if (raw.isNotEmpty()) { st.homePage = if (raw.contains("://") || raw.startsWith("about:")) raw else "https://$raw"; homeSubRef?.text = homeLabel(st.homePage) }
                    }.setNegativeButton("Cancel", null).show()
                }
            }
            homeSubRef?.text = homeLabel(st.homePage)
        }
    }
}

/** About (opened from Settings). The square slot at the top holds the periodic-table cell (about_cell.xml, made by scripts/icon/make_icon.py). */
object AboutScreen {
    /** The reserved spot: holds the cell image (tag "about-cell-slot", 160 dp square, centred above the name). */
    const val CELL_SLOT_TAG = "about-cell-slot"

    fun show(a: MainActivity) {
        val p = a.palette(); val ui = a.ui
        val s = Scaffold(a, p, "About")
        val col = s.column
        val slot = FrameLayout(a).apply { tag = CELL_SLOT_TAG }
        slot.addView(android.widget.ImageView(a).apply { setImageResource(R.drawable.about_cell); contentDescription = "Palladium, element 46"; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        col.addView(slot, LinearLayout.LayoutParams(ui.dp(160), ui.dp(160)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = ui.dp(8); bottomMargin = ui.dp(8) })
        col.addView(ui.text("Palladium", 26f, 700, p.ink).apply { gravity = Gravity.CENTER; letterSpacing = -0.01f }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(ui.text(appVersionLabel, 14f, 400, p.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(6), 0, ui.dp(20)) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val card = s.card()
        card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16))
        card.addView(ui.text("A web browser with its own engine written from scratch: HTML parser, CSS cascade, layout (block, inline, float, flex, grid, table), painting and SVG. No Chromium, Gecko, WebKit or Android WebView.", 15f, 400, p.ink).apply { setLineSpacing(0f, 1.25f) })
        card.addView(ui.text("The interface font is Inter, used under the SIL Open Font License 1.1 (assets/licences/Inter-OFL.txt).", 13f, 400, p.muted).apply { setPadding(0, ui.dp(12), 0, 0) })
        s.show()
    }
}

class ListItem(val title: String, val subtitle: String?, val onClick: () -> Unit, val onLongClick: (() -> Unit)? = null)

/** History, Bookmarks and Downloads: one card of rows with a title and a muted line. */
object ListScreen {
    fun show(a: MainActivity, title: String, empty: String, action: Pair<String, (() -> Unit) -> Unit>? = null, items: () -> List<ListItem>) {
        val p = a.palette(); val ui = a.ui
        lateinit var s: Scaffold
        fun fill() {
            val col = s.column; col.removeAllViews()
            val list = items()
            if (list.isEmpty()) { col.addView(ui.text(empty, 15f, 400, p.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(80), 0, 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)); return }
            val card = s.card()
            list.forEachIndexed { i, item ->
                if (i > 0) card.addView(ui.divider(p.divider))
                val r = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; minimumHeight = ui.dp(56); gravity = Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(10)); background = ui.ripple(null, ui.rippleColor(p)); isClickable = true
                    setOnClickListener { item.onClick() }
                    if (item.onLongClick != null) setOnLongClickListener { item.onLongClick.invoke(); true }
                }
                r.addView(ui.text(item.title, 16f, 400, p.ink).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END })
                if (item.subtitle != null) r.addView(ui.text(item.subtitle, 13f, 400, p.muted).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, ui.dp(2), 0, 0) })
                card.addView(r)
            }
        }
        s = Scaffold(a, p, title, action?.let { act -> act.first to { act.second { fill() } } })
        fill()
        s.show()
    }

    fun history(a: MainActivity) = show(a, "History", "No history yet", "Clear" to { refill -> a.store.clearHistory(); refill() }) {
        a.store.history().take(200).map { v -> ListItem(Tiles.label(v.title, v.url), UrlDisplay.split(v.url).text, { a.popScreen(); a.go(v.url, null) }) }
    }

    fun bookmarks(a: MainActivity) {
        show(a, "Bookmarks", "No bookmarks yet. Use the star in the menu to add one.") {
            a.store.bookmarks().map { b ->
                ListItem(Tiles.label(b.title, b.url), UrlDisplay.split(b.url).text, { a.popScreen(); a.go(b.url, null) }, {
                    AlertDialog.Builder(a).setTitle(Tiles.label(b.title, b.url)).setMessage("Remove this bookmark?")
                        .setPositiveButton("Remove") { _, _ -> a.store.removeBookmark(b.url); a.popScreen(); bookmarks(a) }.setNegativeButton("Cancel", null).show()
                })
            }
        }
    }

    /** Files this app handed to Android's download manager (private tabs' downloads are not listed). */
    fun downloads(a: MainActivity) {
        val dm = a.getSystemService(android.content.Context.DOWNLOAD_SERVICE) as DownloadManager
        show(a, "Downloads", "No downloads yet", "Downloads app" to { _ ->
            try { a.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { a.toast("No app can show the downloads") }
        }) {
            val ids = a.store.downloadIds()
            val out = ArrayList<ListItem>()
            if (ids.isNotEmpty()) try {
                dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray())).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                        val name = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "download"
                        val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val size = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val done = status == DownloadManager.STATUS_SUCCESSFUL
                        val sub = when (status) {
                            DownloadManager.STATUS_SUCCESSFUL -> "Finished" + (if (size > 0) " · " + android.text.format.Formatter.formatShortFileSize(a, size) else "")
                            DownloadManager.STATUS_FAILED -> "Failed"
                            DownloadManager.STATUS_PAUSED -> "Paused"
                            else -> "Downloading…"
                        }
                        out.add(0, ListItem(name, sub, {
                            if (!done) { a.toast(sub) } else try {
                                val uri = dm.getUriForDownloadedFile(id)
                                a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, dm.getMimeTypeForDownloadedFile(id) ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            } catch (e: Exception) { a.toast("No app can open this file") }
                        }))
                    }
                }
            } catch (e: Exception) { a.platform.log("downloads: query failed: $e") }
            out
        }
    }
}
