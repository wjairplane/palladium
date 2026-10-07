package app.palladium.browser

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.SessionFinder
import org.mozilla.geckoview.WebResponse

private const val HOME = "https://duckduckgo.com/"
private const val SEARCH = "https://duckduckgo.com/?q="

class Tab(val session: GeckoSession) {
    var url: String = ""
    var title: String = ""
    var canGoBack = false
    var canGoForward = false
}

class MainActivity : AppCompatActivity() {
    private lateinit var store: Store
    private lateinit var geckoView: GeckoView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var tabsButton: Button
    private lateinit var findBar: LinearLayout
    private lateinit var findText: EditText

    private val tabs = ArrayList<Tab>()
    private var current: Tab? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = Store(this)
        geckoView = findViewById(R.id.gecko)
        urlBar = findViewById(R.id.url)
        progress = findViewById(R.id.progress)
        tabsButton = findViewById(R.id.tabs)
        findBar = findViewById(R.id.findBar)
        findText = findViewById(R.id.findText)

        findViewById<Button>(R.id.back).setOnClickListener { current?.session?.goBack() }
        findViewById<Button>(R.id.forward).setOnClickListener { current?.session?.goForward() }
        findViewById<Button>(R.id.reload).setOnClickListener { current?.session?.reload() }
        tabsButton.setOnClickListener { showTabs() }
        findViewById<Button>(R.id.menu).setOnClickListener { showMenu() }
        urlBar.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                navigate(urlBar.text.toString()); true
            } else false
        }
        findText.setOnEditorActionListener { _, _, _ -> find(forward = true); true }
        findViewById<Button>(R.id.findNext).setOnClickListener { find(true) }
        findViewById<Button>(R.id.findPrev).setOnClickListener { find(false) }
        findViewById<Button>(R.id.findClose).setOnClickListener { closeFind() }

        val start = intent?.data?.toString() ?: HOME
        newTab(start)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.toString()?.let { newTab(it) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val tab = current
        when {
            findBar.visibility == View.VISIBLE -> closeFind()
            tab != null && tab.canGoBack -> tab.session.goBack()
            tabs.size > 1 -> closeTab(tab!!)
            else -> super.onBackPressed()
        }
    }

    // ---- tabs ----

    private fun newTab(url: String) {
        val session = GeckoSession(GeckoSessionSettings.Builder().build())
        val tab = Tab(session)
        attachDelegates(tab)
        session.open(runtime(this))
        tabs.add(tab)
        select(tab)
        session.loadUri(url)
    }

    private fun select(tab: Tab) {
        current = tab
        geckoView.setSession(tab.session)
        urlBar.setText(tab.url)
        progress.visibility = View.INVISIBLE
        tabsButton.text = tabs.size.toString()
    }

    private fun closeTab(tab: Tab) {
        val idx = tabs.indexOf(tab)
        tabs.remove(tab)
        if (tabs.isEmpty()) { newTab(HOME); return }
        if (current === tab) {
            geckoView.releaseSession()
            select(tabs[minOf(idx, tabs.size - 1)])
        }
        tab.session.close()
        tabsButton.text = tabs.size.toString()
    }

    private fun showTabs() {
        val labels = tabs.map { it.title.ifBlank { it.url.ifBlank { "New tab" } } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tabs (${tabs.size})")
            .setItems(labels) { _, i -> select(tabs[i]) }
            .setPositiveButton("New tab") { _, _ -> newTab(HOME) }
            .setNegativeButton("Close current") { _, _ -> current?.let { closeTab(it) } }
            .show()
    }

    private fun attachDelegates(tab: Tab) {
        val s = tab.session
        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession, url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                tab.url = url ?: ""
                if (tab === current) runOnUiThread { urlBar.setText(tab.url) }
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) { tab.canGoBack = canGoBack }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) { tab.canGoForward = canGoForward }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                runOnUiThread { newTab(uri) }
                return null
            }
        }
        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onProgressChange(session: GeckoSession, p: Int) {
                if (tab !== current) return
                runOnUiThread {
                    progress.progress = p
                    progress.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE
                }
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (success && tab.url.startsWith("http")) store.recordVisit(tab.title, tab.url)
            }
        }
        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) { tab.title = title ?: "" }
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) = download(response)
        }
    }

    // ---- omnibox ----

    private fun navigate(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        val target = when {
            text.contains("://") -> text
            !text.contains(' ') && text.contains('.') -> "https://$text"
            else -> SEARCH + Uri.encode(text)
        }
        current?.session?.loadUri(target)
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(urlBar.windowToken, 0)
        geckoView.requestFocus()
    }

    // ---- menu / bookmarks / history / downloads / find ----

    private fun showMenu() {
        val url = current?.url.orEmpty()
        val bookmarked = url.isNotEmpty() && store.isBookmarked(url)
        val items = arrayOf(
            "New tab",
            if (bookmarked) "Remove bookmark" else "Add bookmark",
            "Bookmarks", "History", "Downloads", "Find in page"
        )
        AlertDialog.Builder(this).setItems(items) { _, i ->
            when (i) {
                0 -> newTab(HOME)
                1 -> if (url.isNotEmpty()) {
                    if (bookmarked) store.removeBookmark(url) else store.addBookmark(current!!.title, url)
                }
                2 -> showList("Bookmarks", store.bookmarks(), null)
                3 -> showList("History", store.history(), "Clear" to { store.clearHistory() })
                4 -> startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                5 -> { findBar.visibility = View.VISIBLE; findText.requestFocus() }
            }
        }.show()
    }

    private fun showList(title: String, entries: List<Entry>, action: Pair<String, () -> Unit>?) {
        val b = AlertDialog.Builder(this).setTitle(title)
        if (entries.isEmpty()) b.setMessage("Nothing here yet.")
        else b.setItems(entries.map { it.title }.toTypedArray()) { _, i -> current?.session?.loadUri(entries[i].url) }
        action?.let { (label, fn) -> b.setNeutralButton(label) { _, _ -> fn() } }
        b.show()
    }

    private fun find(forward: Boolean) {
        val q = findText.text.toString()
        if (q.isEmpty()) return
        val flags = if (forward) 0 else SessionFinder.FINDER_FIND_BACKWARDS
        current?.session?.finder?.find(q, flags)
    }

    private fun closeFind() {
        current?.session?.finder?.clear()
        findBar.visibility = View.GONE
        findText.setText("")
    }

    private fun download(response: WebResponse) {
        val req = DownloadManager.Request(Uri.parse(response.uri))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        val name = response.headers["Content-Disposition"]
            ?.substringAfter("filename=", "")?.trim('"', ' ')?.takeIf { it.isNotEmpty() }
            ?: Uri.parse(response.uri).lastPathSegment ?: "download"
        req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
    }

    companion object {
        private var runtime: GeckoRuntime? = null

        fun runtime(context: Context): GeckoRuntime =
            runtime ?: GeckoRuntime.create(
                context.applicationContext,
                GeckoRuntimeSettings.Builder()
                    .contentBlocking(
                        ContentBlocking.Settings.Builder()
                            .antiTracking(ContentBlocking.AntiTracking.STRICT)
                            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS)
                            .build()
                    )
                    .build()
            ).also { runtime = it }
    }
}
