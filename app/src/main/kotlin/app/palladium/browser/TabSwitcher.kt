package app.palladium.browser

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Outline
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import app.palladium.engine.browser.Tab

/** The full-screen tab switcher (design: Tabs): a segmented switch between normal and private tabs, and a two-column grid of cards with thumbnails. */
class TabSwitcher(private val a: MainActivity) {
    private val ui = a.ui
    private var privateMode = false
    private lateinit var screen: FrameLayout
    private lateinit var p: Palette
    private lateinit var scroll: ScrollView
    private lateinit var header: LinearLayout

    fun show() {
        privateMode = a.current?.private == true
        a.captureThumb(a.current)
        screen = FrameLayout(a)
        build()
        a.pushScreen(screen, { p }, bottomInset = false, onInsets = { insetsChanged() })
    }

    /** Rebuilds the whole screen for the current mode (tabs come and go, and the mode switch changes the colours). */
    private fun build() {
        p = a.palette(privateMode)
        screen.removeAllViews()
        screen.setBackgroundColor(p.bg2)
        val match = ViewGroup.LayoutParams.MATCH_PARENT; val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val normal = a.tabs.filter { !it.private }; val priv = a.tabs.filter { it.private }

        header = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(12)) }
        header.addView(ui.iconBtn(R.drawable.ic_back, "Back to page", p.icon, p).apply { setOnClickListener { a.popScreen() } })
        header.addView(ui.hspace(8))
        header.addView(segmented(normal.size, priv.size), LinearLayout.LayoutParams(0, ui.dp(44), 1f))
        header.addView(ui.hspace(8))
        header.addView(ui.iconBtn(R.drawable.ic_menu, "Menu", p.icon, p, 20, 36, 44).apply { setOnClickListener { moreMenu(it) } })
        col.addView(header, LinearLayout.LayoutParams(match, wrap))

        val list = if (privateMode) priv else normal
        scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
        val grid = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(96)) }
        if (list.isEmpty()) {
            grid.addView(ui.text("No private tabs open", 15f, 400, p.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(80), 0, 0) }, LinearLayout.LayoutParams(match, wrap))
        }
        list.chunked(2).forEachIndexed { r, pair ->
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            for (k in 0 until 2) {
                val t = pair.getOrNull(k)
                row.addView(t?.let { card(it) } ?: android.widget.Space(a), LinearLayout.LayoutParams(0, wrap, 1f).apply { if (k > 0) leftMargin = ui.dp(14) })
            }
            grid.addView(row, LinearLayout.LayoutParams(match, wrap).apply { if (r > 0) topMargin = ui.dp(14) })
        }
        scroll.addView(grid)
        col.addView(scroll, LinearLayout.LayoutParams(match, 0, 1f))
        screen.addView(col, FrameLayout.LayoutParams(match, match))

        // "New tab" extended button
        val fab = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(22), 0, ui.dp(22), 0)
            background = ui.ripple(ui.round(p.blue, 18f), if (p.night) 0x33000000 else 0x33FFFFFF, 18f)
            isClickable = true; contentDescription = if (privateMode) "New private tab" else "New tab"
            setOnClickListener { a.popScreen(); a.newTab(if (privateMode) null else a.store.homePage, private = privateMode) }
        }
        fab.addView(ui.icon(R.drawable.ic_plus, 20, p.onBlue)); fab.addView(ui.hspace(10))
        fab.addView(ui.text("New tab", 16f, 600, p.onBlue))
        val fl = FrameLayout.LayoutParams(wrap, ui.dp(56), Gravity.BOTTOM or Gravity.END).apply { rightMargin = ui.dp(20); bottomMargin = ui.dp(32) + a.insets[3] }
        screen.addView(fab, fl)
        a.updateSystemBars()
    }

    /** Called when the window insets change: the button keeps clear of the navigation bar. */
    fun insetsChanged() {
        if (!::screen.isInitialized || screen.childCount < 2) return
        val fab = screen.getChildAt(1)
        (fab.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = ui.dp(32) + a.insets[3]; fab.layoutParams = it }
    }

    private fun segmented(nNormal: Int, nPriv: Int): View {
        val seg = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; background = ui.round(p.segTrack, 22f); setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4)) }
        fun half(label: String, selected: Boolean) = ui.text(label, 14f, if (selected) 600 else 500, if (selected) p.ink else p.icon).apply {
            gravity = Gravity.CENTER; if (selected) background = ui.round(p.segSel, 18f)
        }
        seg.addView(half("$nNormal tabs", !privateMode), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        seg.addView(half(if (nPriv > 0) "Private · $nPriv" else "Private", privateMode), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        // the whole 44 dp high control is the touch target: left half = normal tabs, right half = private tabs
        seg.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                val wantPrivate = e.x > v.width / 2f
                if (wantPrivate != privateMode) { privateMode = wantPrivate; build() }
            }
            true
        }
        seg.contentDescription = "Tabs: ${if (privateMode) "private" else "normal"}"
        return seg
    }

    private fun card(t: Tab): View {
        val current = t === a.current
        val card = FrameLayout(a).apply {
            background = ui.round(p.card, 16f)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, ui.dpf(16)) } }
            if (current) foreground = ui.round(0, 16f, 3f, p.blue)
            isClickable = true; setOnClickListener { a.popScreen(); a.selectTab(t) }
            contentDescription = a.tabTitle(t)
        }
        val inner = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), 0, 0, 0) }
        titleRow.addView(ui.text(a.tabTitle(t), 13f, 600, p.ink).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(ui.iconBtn(R.drawable.ic_close, "Close tab", p.icon, p, 14, 44, 44).apply { setOnClickListener { a.closeTab(t); build() } })
        inner.addView(titleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44)))
        val thumb = ImageView(a).apply { scaleType = ImageView.ScaleType.MATRIX; setBackgroundColor(p.thumbBg) }
        val bmp = a.thumbs[t]
        if (bmp != null) {
            thumb.setImageBitmap(bmp)
            thumb.addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ ->
                if (r - l != or - ol || thumb.imageMatrix.isIdentity) thumb.imageMatrix = Matrix().apply { val s = (r - l).toFloat() / bmp.width; setScale(s, s) }
            }
        }
        inner.addView(thumb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(200)))
        card.addView(inner)
        return card
    }

    private fun moreMenu(anchor: View) {
        val m = PopupMenu(a, anchor)
        val n = a.tabs.count { it.private == privateMode }
        m.menu.add(0, 1, 0, "New tab"); m.menu.add(0, 2, 0, "New private tab")
        if (n > 0) m.menu.add(0, 3, 0, if (privateMode) "Close all private tabs" else "Close all tabs")
        m.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { a.popScreen(); a.newTab(a.store.homePage) }
                2 -> { a.popScreen(); a.newTab(null, private = true) }
                3 -> { a.closeAll(privateMode); build() }
            }
            true
        }
        m.show()
    }
}
