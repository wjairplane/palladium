package app.palladium.browser

import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** A bottom sheet over the whole app (rounded top, drag handle, dim background). Tap outside, drag down or Back closes it. */
class Sheet(private val a: MainActivity, val p: Palette, private val build: (LinearLayout, Sheet) -> Unit) {
    private val ui = a.ui
    private lateinit var view: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var scrim: View
    private var closing = false
    private var inset: ((IntArray) -> Unit)? = null

    fun show() {
        view = FrameLayout(a).apply { isClickable = true }
        scrim = View(a).apply { setBackgroundColor(p.scrim); alpha = 0f; setOnClickListener { dismiss() } }
        panel = CappedColumn(a, 0.92f).apply { orientation = LinearLayout.VERTICAL; background = ui.roundTop(p.bg, 28f); isClickable = true }
        val grab = FrameLayout(a).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(28))
            addView(View(a).apply { background = ui.round(p.handle, 2f) }, FrameLayout.LayoutParams(ui.dp(36), ui.dp(4), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = ui.dp(10) })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        var downY = 0f
        grab.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> { panel.translationY = maxOf(0f, e.rawY - downY); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (e.rawY - downY > ui.dp(96)) dismiss() else panel.animate().translationY(0f).setDuration(150).start()
                    true
                }
                else -> false
            }
        }
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        build(col, this)
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(col) }
        panel.addView(grab)
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        inset = { i -> panel.setPadding(i[0], 0, i[2], i[3] + ui.dp(18)) }
        a.trackInsets(view, inset!!)
        a.root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        a.sheetOpened(this)
        panel.visibility = View.INVISIBLE
        view.post {
            panel.translationY = panel.height.toFloat(); panel.visibility = View.VISIBLE
            panel.animate().translationY(0f).setDuration(220).start()
            scrim.animate().alpha(1f).setDuration(220).start()
        }
    }

    fun dismiss(after: (() -> Unit)? = null) {
        if (closing) return
        closing = true
        a.sheetClosed(this)
        panel.animate().translationY(panel.height.toFloat()).setDuration(180).withEndAction { a.untrackInsets(view); a.root.removeView(view); after?.invoke() }.start()
        scrim.animate().alpha(0f).setDuration(180).start()
    }

    // ---- row builders shared by the menu and the pickers
    fun row(parent: LinearLayout, label: String, trailing: View? = null, onClick: () -> Unit): LinearLayout {
        val r = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(24), 0, ui.dp(24), 0)
            background = ui.ripple(null, ui.rippleColor(p))
            isClickable = true; setOnClickListener { onClick() }
        }
        r.addView(ui.text(label, 16f, 400, p.ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null) r.addView(trailing)
        parent.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(48)))
        return r
    }

    fun switchRow(parent: LinearLayout, label: String, note: String?, on: Boolean, onChange: (Boolean) -> Unit) {
        val sw = SwitchView(a, p).also { it.set(on, false) }
        val r = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(24), 0, ui.dp(24), 0)
            background = ui.ripple(null, ui.rippleColor(p))
            isClickable = true
            setOnClickListener { sw.set(!sw.checked); onChange(sw.checked) }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Switch"; info.isCheckable = true; info.isChecked = sw.checked
                    info.text = label + (if (note != null) ", $note" else "")
                }
            }
        }
        val l = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        l.addView(ui.text(label, 16f, 400, p.ink))
        if (note != null) l.addView(ui.text(note, 13f, 400, p.muted).apply { setPadding(ui.dp(6), 0, 0, 0) })
        r.addView(l, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(sw)
        parent.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(48)))
    }

    /** A title and rows with a check on the chosen one (search engine, home page). */
    companion object {
        fun picker(a: MainActivity, p: Palette, title: String, options: List<Pair<String, String?>>, selected: Int, onPick: (Int) -> Unit) {
            Sheet(a, p) { col, sheet ->
                val ui = a.ui
                col.addView(ui.text(title, 18f, 600, p.ink).apply { setPadding(ui.dp(24), ui.dp(4), ui.dp(24), ui.dp(10)) })
                options.forEachIndexed { i, (label, sub) ->
                    val r = LinearLayout(a).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8)); minimumHeight = ui.dp(52)
                        background = ui.ripple(null, ui.rippleColor(p)); isClickable = true
                        setOnClickListener { sheet.dismiss { onPick(i) } }
                    }
                    val t = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
                    t.addView(ui.text(label, 16f, if (i == selected) 600 else 400, p.ink))
                    if (sub != null) t.addView(ui.text(sub, 13f, 400, p.muted).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, ui.dp(2), 0, 0) })
                    r.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (i == selected) r.addView(ui.icon(R.drawable.ic_check, 22, p.accentText))
                    col.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
            }.show()
        }
    }
}
