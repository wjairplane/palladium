package app.palladium.browser

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The new tab page, drawn natively (design: New tab): logo, search box, round tiles for bookmarks with an Add tile, and recent pages. */
class NewTabView(private val a: MainActivity) : ScrollView(a) {
    private val ui = a.ui

    init { isVerticalScrollBarEnabled = false; isFillViewport = true }

    fun refresh(p: Palette) {
        setBackgroundColor(p.bg)
        removeAllViews()
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(ui.dp(20), ui.dp(56), ui.dp(20), ui.dp(32)) }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT; val match = ViewGroup.LayoutParams.MATCH_PARENT

        // logo + name
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(LogoView(a, if (p.night) 0xFF0B57D0.toInt() else p.blue).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)) })
        head.addView(ui.text("Palladium", 30f, 600, p.ink).apply { letterSpacing = -0.02f; setPadding(ui.dp(12), 0, 0, 0) })
        col.addView(head)

        // search box
        val box = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = ui.round(p.pill, 28f); setPadding(ui.dp(20), 0, ui.dp(20), 0) }
        box.addView(ui.icon(R.drawable.ic_search, 20, p.icon))
        val et = EditText(a).apply {
            setSingleLine(); hint = "Search or type a web address"; contentDescription = "Search or type a web address"
            typeface = Inter.get(a, 400); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(p.ink); setHintTextColor(p.faint)
            background = null; includeFontPadding = false; setPadding(ui.dp(12), 0, 0, 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { v, action, _ -> if (action == EditorInfo.IME_ACTION_GO) { val s = v.text.toString(); v.text = ""; a.go(s, v); true } else false }
        }
        box.addView(et, LinearLayout.LayoutParams(0, ui.dp(56), 1f))
        col.addView(box, LinearLayout.LayoutParams(match, ui.dp(56)).apply { topMargin = ui.dp(28) })

        // tiles: bookmarks (up to 11) and Add
        val marks = a.store.bookmarks().take(11)
        val cells = ArrayList<View>()
        marks.forEachIndexed { i, b -> cells.add(tile(p, i, Tiles.letter(b.title, b.url), Tiles.label(b.title, b.url), b)) }
        cells.add(addTile(p))
        val grid = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        cells.chunked(4).forEachIndexed { r, rowCells ->
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            for (k in 0 until 4) {
                val v = rowCells.getOrNull(k)
                val lp = LinearLayout.LayoutParams(0, wrap, 1f).apply { if (k > 0) leftMargin = ui.dp(8) }
                row.addView(v ?: android.widget.Space(a), lp)
            }
            grid.addView(row, LinearLayout.LayoutParams(match, wrap).apply { if (r > 0) topMargin = ui.dp(18) })
        }
        col.addView(grid, LinearLayout.LayoutParams(match, wrap).apply { topMargin = ui.dp(28) })

        // recent
        val recent = a.store.history().take(3)
        if (recent.isNotEmpty()) {
            val rc = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            rc.addView(ui.text("Recent", 13f, 600, p.muted).apply { setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(6)) })
            val now = System.currentTimeMillis()
            for (v in recent) {
                val r = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ui.dp(48)
                    setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(12)); background = ui.ripple(null, ui.rippleColor(p))
                    isClickable = true; setOnClickListener { a.go(v.url, null) }
                }
                r.addView(ui.text(Tiles.label(v.title, v.url), 15f, 400, p.ink).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, wrap, 1f))
                r.addView(ui.text(RelativeTime.format(now, v.time), 13f, 400, p.muted).apply { setPadding(ui.dp(12), 0, 0, 0) })
                rc.addView(ui.divider(p.divider)); rc.addView(r)
            }
            col.addView(rc, LinearLayout.LayoutParams(match, wrap).apply { topMargin = ui.dp(32) })
        }
        addView(col, FrameLayout.LayoutParams(match, wrap))
    }

    private fun circle(p: Palette, bg: Int, fg: Int, letter: String): TextView = ui.text(letter, 19f, 700, fg).apply {
        gravity = Gravity.CENTER; background = ui.oval(bg)
    }

    private fun tile(p: Palette, index: Int, letter: String, label: String, b: Bookmark): View {
        val (bg, fg) = Tiles.colors(index, p.night)
        val cell = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; isClickable = true
            background = ui.ripple(null, ui.rippleColor(p), 12f); contentDescription = label
            setOnClickListener { a.go(b.url, null) }
            setOnLongClickListener { longPress(b); true }
        }
        cell.addView(circle(p, bg, fg, letter), LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)))
        cell.addView(ui.text(label, 13f, 400, p.ink).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, ui.dp(8), 0, 0) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return cell
    }

    private fun addTile(p: Palette): View {
        val cell = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; isClickable = true
            background = ui.ripple(null, ui.rippleColor(p), 12f); contentDescription = "Add a shortcut"
            setOnClickListener { addShortcut() }
        }
        val c = android.widget.ImageView(a).apply {
            setImageResource(R.drawable.ic_plus); setColorFilter(p.muted); scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            val pad = ui.dp(16); setPadding(pad, pad, pad, pad)
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0); setStroke(ui.dp(1.5f), if (p.night) 0xFF5A5C66.toInt() else 0xFFB9BDC3.toInt(), ui.dpf(4), ui.dpf(3)) }
        }
        cell.addView(c, LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)))
        cell.addView(ui.text("Add", 13f, 400, p.ink).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(8), 0, 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return cell
    }

    /** Add a tile: asks for a web address and a name, and saves them as a bookmark. */
    private fun addShortcut() {
        val pad = ui.dp(20)
        val form = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, ui.dp(8), pad, 0) }
        val url = EditText(a).apply { hint = "Web address"; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        val name = EditText(a).apply { hint = "Name (optional)"; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        form.addView(url); form.addView(name)
        AlertDialog.Builder(a).setTitle("Add a shortcut").setView(form)
            .setPositiveButton("Add") { _, _ ->
                val raw = url.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val u = if (raw.contains("://")) raw else "https://$raw"
                a.store.addBookmark(u, name.text.toString().trim().ifEmpty { UrlDisplay.shortHost(u) })
                a.refreshHome()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun longPress(b: Bookmark) {
        AlertDialog.Builder(a).setTitle(Tiles.label(b.title, b.url)).setItems(arrayOf("Open in new tab", "Open in private tab", "Remove")) { _, i ->
            when (i) {
                0 -> a.newTab(b.url)
                1 -> a.newTab(b.url, private = true)
                2 -> { a.store.removeBookmark(b.url); a.refreshHome() }
            }
        }.show()
    }
}

/** The private tab's start page (design: Private): the glasses icon and what private tabs do and do not do. */
class PrivateHomeView(private val a: MainActivity) : ScrollView(a) {
    private val ui = a.ui
    init { isVerticalScrollBarEnabled = false }
    fun refresh(p: Palette) {
        setBackgroundColor(p.bg)
        removeAllViews()
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(ui.dp(32), ui.dp(96), ui.dp(32), ui.dp(32)) }
        val circle = FrameLayout(a).apply { background = ui.oval(0xFF2E2A4A.toInt()) }
        circle.addView(ui.icon(R.drawable.ic_incognito_big, 44, p.accentText), FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER))
        col.addView(circle, LinearLayout.LayoutParams(ui.dp(88), ui.dp(88)))
        col.addView(ui.text("Private tab", 26f, 700, p.ink).apply { letterSpacing = -0.01f; gravity = Gravity.CENTER; setPadding(0, ui.dp(20), 0, 0) })
        col.addView(ui.text("Palladium won’t keep history, cookies or site data from private tabs. They’re cleared when you close your last private tab.", 16f, 400, p.muted)
            .apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.28f); setPadding(0, ui.dp(20), 0, 0) })
        col.addView(ui.text("Websites and your network can still see what you visit.", 14f, 400, p.faint).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.28f); setPadding(0, ui.dp(20), 0, 0) })
        addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}
