package app.palladium.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.palladium.engine.browser.Forms
import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.Text
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.Cookie
import app.palladium.engine.net.CookieJar
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Profiler
import app.palladium.engine.selftest.SelfTestPlan
import app.palladium.engine.selftest.SelfTestReport
import app.palladium.engine.selftest.SelfTestStop
import app.palladium.engine.selftest.SelfTestOutcome
import app.palladium.engine.paint.Highlight
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity(), TabListener {
    private lateinit var store: Store
    private val platform by lazy { AndroidPlatform() }
    /**
     * Private tabs log only their timing summaries, with any URL replaced: the engine's other lines (slow scripts, console messages,
     * script errors) name the page's URLs or show its content, and the log is kept on disk.
     */
    private val privatePlatform by lazy {
        object : app.palladium.engine.page.Platform by platform {
            override fun log(msg: String) {
                if (PRIVATE_LOG_PREFIXES.any { msg.startsWith(it) }) platform.log("(private tab) " + msg.replace(URL_PATTERN, "(url)"))
            }
        }
    }
    private val cookies = CookieJar()
    /** The disk cache lives in the app's private cache dir (the system may clear it); private tabs use [privateHttp], which keeps nothing. */
    private val http by lazy { HttpClient(cookies).also { it.cache.dir = java.io.File(cacheDir, "http"); it.acceptLanguage = deviceAcceptLanguage(); it.platformVersion = devicePlatformVersion() } }
    private val privateHttp by lazy { HttpClient(CookieJar()).also { it.cacheEnabled = false; it.acceptLanguage = deviceAcceptLanguage(); it.platformVersion = devicePlatformVersion(); if (store.desktopMode) it.userAgent = DESKTOP_UA } }
    /** The Android release as a three-part version (`14` -> `14.0.0`), for `Sec-CH-UA-Platform-Version`. */
    private fun devicePlatformVersion(): String = android.os.Build.VERSION.RELEASE.let { r -> r + ".0".repeat(maxOf(0, 2 - r.count { it == '.' })) }
    /** `Accept-Language` from the device's language list (`ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7`); `navigator.languages` reads the same. */
    /** The msg/emsg, line and script of a page's jserror beacon URL. */
    private fun selfTestReport(u: String): String = u.substringAfter('?', "").split('&').filter { it.substringBefore('=') in setOf("msg", "emsg", "line", "script", "srcpg") }.joinToString(" ") { k -> k.substringBefore('=') + "=" + try { java.net.URLDecoder.decode(k.substringAfter('='), "UTF-8").take(300) } catch (e: Exception) { k.substringAfter('=').take(300) } }

    private fun deviceAcceptLanguage(): String { val l = resources.configuration.locales; return HttpClient.acceptLanguageFor((0 until l.size()).map { l.get(it).toLanguageTag() }) }
    private val main = Handler(Looper.getMainLooper())

    private val pendingCookies = java.util.concurrent.atomic.AtomicReference<List<Cookie>?>()
    private val tabs = ArrayList<Tab>()
    private var current: Tab? = null

    private lateinit var pageView: PageView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var backBtn: TextView
    private lateinit var fwdBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var tabsBtn: TextView
    private lateinit var content: FrameLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findText: EditText
    private lateinit var findCount: TextView
    private var editor: EditText? = null
    private var editing: Element? = null

    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReporter.install(this)
        // once per process, before anything logs: the lines survive a kill, and a stalled UI thread gets its stack logged
        platform.diskLog = diskLog ?: DiskLog(filesDir).also { diskLog = it }
        if (platform.media == null) platform.media = AndroidMediaPlatform(applicationContext) { platform.log(it) }
        if (watchdog == null) watchdog = MainThreadWatchdog { platform.log(it) }.also { it.start() }
        store = Store(this)
        SelfTestFiles.restoreJavascript(this, store)   // a self-test that was killed had turned JavaScript on
        setUpProfiler()
        restoreCookies()
        // every cookie a response sets calls this (on fetch threads): keep only the newest list and write it once from the UI thread
        cookies.persist = { list -> if (pendingCookies.getAndSet(list) == null) main.post { pendingCookies.getAndSet(null)?.let { persistCookies(it) } } }
        buildUi()
        val saved = store.savedTabs()
        val initial = intentUrl(intent)
        if (saved.isNotEmpty()) for (u in saved) newTab(u, select = false)
        if (initial != null) newTab(initial) else if (tabs.isEmpty()) newTab(store.homePage) else selectTab(tabs.last())
        handleAdbIntent(intent)
        val crash = CrashReporter.takePending(this)
        if (!showInterruptedSelfTest(crash) && crash != null) CrashReporter.show(this, "Palladium closed unexpectedly", crash)
    }

    // ------------------------------------------------------------------ self-test
    @Volatile private var selfTest: SelfTestController? = null
    private var pendingSelfTest: Pair<SelfTestOutcome, java.io.File?>? = null

    private fun startSelfTest() {
        if (selfTest?.running == true) { toast("A self-test is already running"); return }
        val t = current ?: return
        if (t.private) { toast("The self-test can't run in a private tab"); return }
        val plan = SelfTestPlan.parse(SelfTestFiles.readPlan(this))
        val problem = plan.fallbackReason?.let { "\n\nPlan problem: $it. The built-in baseline will run." } ?: ""
        AlertDialog.Builder(this).setTitle("Run the self-test?")
            .setMessage("Plan: ${plan.name}\n${plan.buildNote}\n\nRuns about ${plan.estimatedMinutes} minutes; turns JavaScript on for the run; don't switch apps.$problem")
            .setPositiveButton("Start") { _, _ -> runSelfTest(t, plan, false) }
            .setNegativeButton("Cancel", null).show()
    }

    /**
     * Starts [plan] in [t] at once. [forAdb]: the run was asked for by an adb intent (see [handleAdbIntent]): when it ends the zip and the
     * report are also copied to the app's external files folder, where `adb pull` reaches them.
     */
    private fun runSelfTest(t: Tab, plan: SelfTestPlan, forAdb: Boolean) {
        val c = SelfTestController(this, t, pageView, platform, store, { tabs.toList() }, content, plan, { tb, hidden -> selfTestHide(tb, hidden) },
            { outcome, zip -> selfTest = null; http.trace = null; pendingSelfTest = Pair(outcome, zip); if (forAdb) copyForAdb(outcome, zip); if (onScreen) showSelfTestResult() },
            { e -> val ed = editor; if (ed != null && editing === e && ed.text.toString() != Forms.value(e)) ed.setText(Forms.value(e)) })
        selfTest = c
        // the request headers Google's servers get from us (cookie names only, never values), in the step logs
        http.trace = { u, l ->
            val host = u.substringAfter("://").substringBefore('/')
            if (host.contains("google")) platform.log("net: $l")
            // YouTube: the player, its media requests and their answers (the request line without headers)
            else if (host.contains("youtube.com") || host.contains("googlevideo.com")) platform.log("net: " + l.substringBefore(" | ").take(300))
            // a page's own error reporter (Google's /httpservice/retry/jserror) telling its server about a script error in our engine: say it plainly
            if (u.contains("/jserror") && !l.startsWith("  ->")) platform.log("page reported a script error to its server: " + selfTestReport(u))
        }
        c.start()
    }

    /**
     * adb control for the emulator (debug and preview builds only, since this activity is exported). Extras:
     * `timescale` (float): [Page.timeScale], the slow-device factor for budgets and waits, kept until the process ends;
     * `selftest_plan` (a file the app can read, or an http(s) URL; "shipped" is the plan in the APK): start the self-test at once with that plan,
     * its times multiplied by the time scale. When it ends, `selftest.zip` and `selftest-report.txt` are in `Android/data/<id>/files/`.
     */
    private fun handleAdbIntent(i: Intent?) {
        if (i == null || !(BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "preview")) return
        if (i.hasExtra("timescale")) {
            val f = i.getFloatExtra("timescale", 1f).toDouble().coerceIn(1.0, 100.0)
            app.palladium.engine.page.Page.timeScale = f
            platform.log("adb: time scale $f")
        }
        val src = i.getStringExtra("selftest_plan") ?: return
        i.removeExtra("selftest_plan")
        java.io.File(getExternalFilesDir(null), "selftest.zip").delete(); java.io.File(getExternalFilesDir(null), "selftest-report.txt").delete()
        Thread {
            val text: String? = try {
                if (src == "shipped") SelfTestFiles.readPlan(this)
                else if (src.startsWith("http://") || src.startsWith("https://")) java.net.URL(src).openStream().bufferedReader().use { it.readText() }
                else java.io.File(src).readText()
            } catch (e: Exception) { platform.log("adb: could not read the plan $src: $e"); null }
            main.post {
                val t = current
                if (text == null || t == null) return@post
                val plan = SelfTestPlan.parse(text)
                platform.log("adb: self-test '${plan.name}' ${plan.version}, ${plan.steps.size} steps, time scale ${app.palladium.engine.page.Page.timeScale}" + (plan.fallbackReason?.let { " (plan problem: $it)" } ?: ""))
                runSelfTest(t, plan.scaled(app.palladium.engine.page.Page.timeScale), true)
            }
        }.start()
    }

    private fun copyForAdb(outcome: SelfTestOutcome, zip: java.io.File?) {
        try {
            val dir = getExternalFilesDir(null) ?: return
            java.io.File(dir, "selftest-report.txt").writeText(outcome.report)
            zip?.copyTo(java.io.File(dir, "selftest.zip"), overwrite = true)   // last: its appearance says the run is over
            platform.log("adb: self-test done, ${outcome.headline}")
        } catch (e: Exception) { platform.log("adb: could not copy the report: $e") }
    }

    /** Hide or show the tab the way onPause and onResume do (page timers wait while it is hidden), without leaving the app. */
    private fun selfTestHide(t: Tab, hidden: Boolean) {
        if (hidden) watchdog?.pause() else watchdog?.resume()
        t.visible = !hidden && onScreen
    }

    private fun showSelfTestResult() {
        val p = pendingSelfTest ?: return
        pendingSelfTest = null
        SelfTestUi.showResult(this, p.first.headline, if (p.first.finished) "" else "Stopped because " + (p.first.stopReason?.text ?: "of an error") + ".", p.first.report, p.second)
    }

    /** A self-test report whose run never ended: the app was killed or crashed during it. Offers the partial report; true if it did. */
    private fun showInterruptedSelfTest(crash: String?): Boolean {
        val f = SelfTestFiles.reportFile(this)
        val text = try { if (f.exists()) f.readText() else null } catch (e: Exception) { null } ?: return false
        val u = SelfTestReport.unfinished(text) ?: return false
        val fixed = SelfTestReport.markInterrupted(text, crash)
        try { f.writeText(fixed) } catch (e: Exception) {}
        val zip = try { SelfTestFiles.makeZip(this, SelfTestFiles.zipName(f.lastModified())) } catch (e: Exception) { null }
        SelfTestUi.showResult(this, "The last self-test stopped at step ${u.step} (${u.url})", "Crash text: " + (crash?.take(1500) ?: "none was recorded (the app may have been closed)"), fixed, zip)
        return true
    }

    /** The engine's sampling profiler (slow loads and layouts into the diagnostics log), and the device facts its reports start with. */
    private fun setUpProfiler() {
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val build = (if (debuggable) "debuggable" else "not debuggable") + " build, " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL +
            ", Android " + android.os.Build.VERSION.RELEASE + " (API " + android.os.Build.VERSION.SDK_INT + ")"
        Profiler.enabled = store.profiler
        Profiler.describeRuntime = { build }
        // ART's own counters (API 23+): collections and their total time since the process started
        Profiler.gcStats = {
            val n = android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull(); val ms = android.os.Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull()
            val bn = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-count")?.toLongOrNull(); val bms = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-time")?.toLongOrNull()
            if (n != null && ms != null) (if (bn != null && bms != null) longArrayOf(n, ms, bn, bms) else longArrayOf(n, ms)) else null
        }
        Profiler.allocatedBytes = { android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: -1L }
        // what can make every phase of a load slower at once without any code changing: power saving, a hot device, a process that has just started (cold JIT)
        Profiler.deviceState = {
            val pm = getSystemService(android.os.PowerManager::class.java)
            "power save " + (if (pm.isPowerSaveMode) "on" else "off") +
                (if (android.os.Build.VERSION.SDK_INT >= 29) ", thermal status ${pm.currentThermalStatus}" else "") +
                ", process up ${(android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) / 1000} s"
        }
        if (!appInfoLogged) {
            appInfoLogged = true
            val rt = Runtime.getRuntime()
            platform.log("app: $build, ${rt.availableProcessors()} cores, heap limit ${rt.maxMemory() shr 20} MB, profiler ${if (store.profiler) "on" else "off"}")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intentUrl(intent)?.let { newTab(it) }
        handleAdbIntent(intent)
    }

    private fun intentUrl(i: Intent?): String? = when (i?.action) {
        Intent.ACTION_VIEW -> i.dataString
        Intent.ACTION_WEB_SEARCH -> i.getStringExtra("query")?.let { q -> store.searchEngine.replace("%s", java.net.URLEncoder.encode(q, "UTF-8")) }
        Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.let { t -> Regex("https?://\\S+").find(t)?.value ?: t }
        else -> null
    }

    override fun onResume() { super.onResume(); watchdog?.resume(); onScreen = true; applyVisibility(); showSelfTestResult() }

    override fun onPause() {
        super.onPause()
        selfTest?.let { if (it.running) it.stop(SelfTestStop.BACKGROUND) }   // timers pause in the background: the run's timings would be wrong
        watchdog?.pause()   // time spent in the background is not the UI thread stalling
        onScreen = false; applyVisibility()
        store.saveTabs(tabs.filter { !it.private }.map { it.url })
    }

    /** Page timers run only for the selected tab while the app is on screen. */
    private var onScreen = false
    private fun applyVisibility() { for (x in tabs) x.visible = onScreen && x === current }

    // ------------------------------------------------------------------ UI
    private fun btn(label: String, desc: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
        text = label; contentDescription = desc
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        gravity = Gravity.CENTER
        setTextColor(0xFF3C4043.toInt())
        val p = (8 * dp).toInt(); setPadding(p, 0, p, 0)
        minWidth = (40 * dp).toInt()
        setOnClickListener(onClick)
        background = selectableBg()
    }
    private fun selectableBg() = TypedValue().let { tv -> theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true); getDrawable(tv.resourceId) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF1F3F4.toInt()) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt()) }
        backBtn = btn("‹", "Back") { current?.back() }
        fwdBtn = btn("›", "Forward") { current?.forward() }
        urlBar = EditText(this).apply {
            setSingleLine(); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            hint = "Search or type URL"
            background = GradientDrawable().apply { cornerRadius = 20 * dp; setColor(Color.WHITE) }
            val p = (12 * dp).toInt(); setPadding(p, (8 * dp).toInt(), p, (8 * dp).toInt())
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, action, ev ->
                if (action == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString()); true } else false
            }
        }
        reloadBtn = btn("⟳", "Reload") { val t = current ?: return@btn; if (t.loading) t.stop() else t.reload() }
        tabsBtn = btn("1", "Tabs") { showTabs() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setTypeface(typeface, Typeface.BOLD) }
        val menuBtn = btn("⋮", "Menu") { showMenu(it) }
        bar.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()))
        bar.addView(fwdBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()))
        bar.addView(urlBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(reloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()))
        bar.addView(tabsBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()))
        bar.addView(menuBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        content = FrameLayout(this)
        pageView = PageView(this, platform.measurer)
        pageView.log = { platform.log(it) }
        pageView.onLongPressNode = { n, x, y -> longPress(n) }
        pageView.onScrollChanged = { updateEditorPosition() }
        pageView.onPainted = { updateEditorPosition() }
        content.addView(pageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pageView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) onViewportChanged() }
        // find bar
        findBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Color.WHITE); visibility = View.GONE; elevation = 4 * dp }
        findText = EditText(this).apply { setSingleLine(); hint = "Find in page"; imeOptions = EditorInfo.IME_ACTION_SEARCH }
        findCount = TextView(this).apply { setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0) }
        findBar.addView(findText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(findCount)
        findBar.addView(btn("˄", "Previous") { findStep(-1) })
        findBar.addView(btn("˅", "Next") { findStep(1) })
        findBar.addView(btn("✕", "Close") { closeFind() })
        findText.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { find(s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        content.addView(findBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(bar)
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (3 * dp).toInt()))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // Targeting SDK 35 forces edge-to-edge: keep the toolbar clear of the status/navigation bars and the keyboard.
        @Suppress("DEPRECATION")
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        setContentView(root)
    }

    private fun onViewportChanged() {
        val w = pageView.deviceCssWidth(); val h = pageView.deviceCssHeight()
        for (t in tabs) {
            val dw = if (store.desktopMode) 1024.0 else w
            // the same size again (the view measured after coming back to the screen) changes nothing: no resize event, no layout
            val changed = Math.abs(t.page.deviceWidth - dw) > 0.01 || Math.abs(t.page.deviceHeight - h) > 0.01
            t.deviceWidth = dw; t.deviceHeight = h; t.page.deviceWidth = dw; t.page.deviceHeight = h
            if (changed) t.page.dirty = true
        }
        pageView.requestLayoutAsync(); pageView.invalidate()
    }

    private fun go(input: String) {
        hideKeyboard(urlBar); urlBar.clearFocus()
        val t = current ?: newTab(null)
        t.searchTemplate = store.searchEngine
        t.navigate(input)
    }

    private fun hideKeyboard(v: View) { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) }

    // ------------------------------------------------------------------ tabs
    private fun newTab(url: String?, select: Boolean = true, private: Boolean = false): Tab {
        val t = Tab(if (private) privatePlatform else platform, if (private) privateHttp else http, this)
        t.private = private
        t.searchTemplate = store.searchEngine
        t.darkMode = store.darkMode
        t.javascriptEnabled = store.javascript
        t.deviceWidth = if (store.desktopMode) 1024.0 else (pageView.deviceCssWidth().takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels / dp).toDouble())
        t.deviceHeight = pageView.deviceCssHeight().takeIf { it > 0 } ?: (resources.displayMetrics.heightPixels / dp).toDouble()
        t.devicePixelRatio = resources.displayMetrics.density.toDouble()
        if (store.desktopMode) http.userAgent = DESKTOP_UA
        t.visible = false
        tabs.add(t)
        if (url == null || url == "about:home") showHome(t) else t.load(t.resolveInput(url))
        if (select) selectTab(t)
        updateChrome()
        return t
    }

    private fun showHome(t: Tab) {
        val marks = store.bookmarks().take(12)
        val items = marks.joinToString("") { "<a class=tile href=\"${t.page.escape(it.url)}\"><b>${t.page.escape(it.title.take(1).uppercase())}</b><span>${t.page.escape(it.title.ifEmpty { it.url }.take(28))}</span></a>" }
        val html = """<!doctype html><html><head><meta name=viewport content="width=device-width"><title>New tab</title><style>
body{font-family:sans-serif;margin:0;padding:48px 20px;background:#f8f9fa;color:#202124}
h1{font-size:28px;font-weight:600;text-align:center;color:#0b57d0;margin:24px 0 8px}
p.sub{text-align:center;color:#5f6368;margin:0 0 28px}
form{display:flex;background:#fff;border:1px solid #dadce0;border-radius:24px;padding:4px 6px 4px 16px;box-shadow:0 1px 6px rgba(32,33,36,.15)}
form input[type=text]{flex:1;border:0;background:transparent;font-size:16px;padding:10px 0}
form button{border:0;background:#0b57d0;color:#fff;border-radius:18px;padding:8px 16px;font-size:14px}
.tiles{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin-top:32px}
.tile{display:flex;flex-direction:column;align-items:center;text-decoration:none;color:#3c4043;font-size:12px;text-align:center}
.tile b{width:44px;height:44px;border-radius:50%;background:#e8f0fe;color:#0b57d0;display:block;line-height:44px;font-size:18px;margin-bottom:6px}
</style></head><body><h1>Palladium</h1><p class=sub>An independent web engine</p>
<form action="${t.page.escape(store.searchEngine.substringBefore('?'))}" method=get><input type=text name=q placeholder="Search the web"><button>Search</button></form>
<div class=tiles>$items</div></body></html>"""
        t.page.loadHtml(html, "about:home")
        t.history.add(app.palladium.engine.browser.HistoryEntry("about:home", "New tab")); t.index = t.history.size - 1
        t.page.dirty = true
    }

    private fun selectTab(t: Tab) {
        current = t
        applyVisibility()
        pageView.tab = t
        commitEditor()
        updateChrome()
        pageView.scrollToY(t.lastScrollY)
    }

    private fun closeTab(t: Tab) {
        val i = tabs.indexOf(t)
        tabs.remove(t); t.close()
        if (t.private && tabs.none { it.private }) privateHttp.storage.clear()   // the last private tab is gone: so is what its pages stored
        if (tabs.isEmpty()) newTab(store.homePage)
        else if (current === t) selectTab(tabs[minOf(i, tabs.size - 1)])
        updateChrome()
    }

    private fun showTabs() {
        val labels = tabs.map { (if (it.private) "🕶 " else "") + it.title.take(60) }.toTypedArray()
        val list = ListView(this)
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels.toMutableList()) {}
        list.adapter = adapter
        val d = AlertDialog.Builder(this).setTitle("Tabs (${tabs.size})").setView(list)
            .setPositiveButton("New tab") { _, _ -> newTab(store.homePage) }
            .setNeutralButton("Close current") { _, _ -> current?.let { closeTab(it) } }
            .setNegativeButton("Private tab") { _, _ -> newTab(store.homePage, private = true) }
            .create()
        list.setOnItemClickListener { _, _, pos, _ -> selectTab(tabs[pos]); d.dismiss() }
        list.setOnItemLongClickListener { _, _, pos, _ -> closeTab(tabs[pos]); d.dismiss(); true }
        d.show()
    }

    // ------------------------------------------------------------------ menu
    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        val t = current
        m.menu.add(0, 1, 0, "New tab"); m.menu.add(0, 2, 0, "New private tab")
        m.menu.add(0, 3, 0, if (t != null && store.isBookmarked(t.url)) "Remove bookmark" else "Add bookmark")
        m.menu.add(0, 4, 0, "Bookmarks"); m.menu.add(0, 5, 0, "History")
        m.menu.add(0, 6, 0, "Find in page"); m.menu.add(0, 7, 0, "Share")
        m.menu.add(0, 8, 0, "Desktop site").apply { isCheckable = true; isChecked = store.desktopMode }
        m.menu.add(0, 9, 0, "Dark pages").apply { isCheckable = true; isChecked = store.darkMode }
        m.menu.add(0, 12, 0, "JavaScript (experimental)").apply { isCheckable = true; isChecked = store.javascript }
        if (t?.scriptsBusy == true) m.menu.add(0, 13, 0, "Stop page scripts")
        m.menu.add(0, 14, 0, "Self-test"); m.menu.add(0, 15, 0, "Last self-test report")
        m.menu.add(0, 10, 0, "View source"); m.menu.add(0, 11, 0, "Settings")
        m.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> newTab(store.homePage)
                2 -> newTab(store.homePage, private = true)
                3 -> t?.let { if (store.isBookmarked(it.url)) store.removeBookmark(it.url) else store.addBookmark(it.url, it.title); toast(if (store.isBookmarked(it.url)) "Bookmarked" else "Bookmark removed") }
                4 -> pickUrl("Bookmarks", store.bookmarks().map { it.title.ifEmpty { it.url } to it.url })
                5 -> pickUrl("History", store.history().take(200).map { it.title.ifEmpty { it.url } to it.url }, clear = { store.clearHistory() })
                6 -> openFind()
                7 -> t?.let { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, it.url).putExtra(Intent.EXTRA_SUBJECT, it.title), "Share")) }
                8 -> { store.desktopMode = !store.desktopMode; http.userAgent = if (store.desktopMode) DESKTOP_UA else HttpClient.MOBILE_UA; privateHttp.userAgent = http.userAgent; onViewportChanged(); t?.reload() }
                9 -> { store.darkMode = !store.darkMode; for (x in tabs) x.darkMode = store.darkMode; t?.reload() }
                12 -> { store.javascript = !store.javascript; for (x in tabs) x.javascriptEnabled = store.javascript; t?.reload() }
                13 -> { t?.stopScripts(); toast("Page scripts stopped") }
                14 -> startSelfTest()
                15 -> SelfTestUi.showLast(this)
                10 -> t?.let { src -> Thread { val data = "data:text/plain;charset=utf-8," + java.net.URLEncoder.encode(sourceOf(src), "UTF-8").replace("+", "%20"); main.post { newTab(null).load(data) } }.start() }   // a big DOM takes a while to serialize: not on the UI thread
                11 -> showSettings()
            }
            true
        }
        m.show()
    }

    private fun sourceOf(t: Tab): String {
        fun ser(n: Node): String = when (n) {
            is Text -> n.data
            is Element -> "<${n.localName}" + n.attrs.entries.joinToString("") { " ${it.key}=\"${it.value}\"" } + ">" + n.children.joinToString("") { ser(it) } + "</${n.localName}>"
            else -> n.children.joinToString("") { ser(it) }
        }
        repeat(3) { try { return t.page.doc.documentElement?.let { ser(it) } ?: "" } catch (e: RuntimeException) {} }   // a page script changed the DOM meanwhile: try again
        return ""
    }

    private fun pickUrl(title: String, items: List<Pair<String, String>>, clear: (() -> Unit)? = null) {
        if (items.isEmpty()) { toast("Nothing here yet"); return }
        val b = AlertDialog.Builder(this).setTitle(title).setItems(items.map { it.first }.toTypedArray()) { _, i -> current?.load(items[i].second) }
        if (clear != null) b.setNeutralButton("Clear") { _, _ -> clear() }
        b.show()
    }

    private fun showSettings() {
        val engines = listOf("DuckDuckGo (HTML)" to "https://html.duckduckgo.com/html/?q=%s", "DuckDuckGo Lite" to "https://lite.duckduckgo.com/lite/?q=%s", "Google" to "https://www.google.com/search?q=%s", "Bing" to "https://www.bing.com/search?q=%s", "Wikipedia" to "https://en.m.wikipedia.org/w/index.php?search=%s", "Startpage" to "https://www.startpage.com/do/search?q=%s")
        val opts = engines.map { "Search: " + it.first }.toTypedArray() + arrayOf("Set home page to current", "Clear cookies and site data", "Clear cache", "Diagnostics log", "Profile slow loads: " + (if (store.profiler) "on" else "off"), "About")
        AlertDialog.Builder(this).setTitle("Settings").setItems(opts) { _, i ->
            when {
                i < engines.size -> { store.searchEngine = engines[i].second; for (t in tabs) t.searchTemplate = store.searchEngine; toast("Search engine: ${engines[i].first}") }
                i == engines.size -> current?.let { store.homePage = it.url; toast("Home page set") }
                i == engines.size + 1 -> { cookies.clear(); http.storage.clear(); toast("Cookies and site data cleared") }
                i == engines.size + 2 -> { http.clearCache(); toast("Cache cleared") }
                i == engines.size + 3 -> CrashReporter.show(this, "Diagnostics log", platform.recentLog().ifEmpty { "(empty)" })
                i == engines.size + 4 -> { store.profiler = !store.profiler; Profiler.enabled = store.profiler; toast("Profiling slow loads " + (if (store.profiler) "on" else "off")) }
                else -> AlertDialog.Builder(this).setTitle("Palladium").setMessage("A web browser with its own engine written from scratch: HTML parser, CSS cascade, layout (block, inline, float, flex, grid, table), painting and SVG. No Chromium, Gecko or WebKit.").setPositiveButton("OK", null).show()
            }
        }.show()
    }

    // ------------------------------------------------------------------ long press / downloads
    private fun longPress(n: Node?) {
        var link: Element? = null; var img: Element? = null
        var x = n
        while (x != null) { if (x is Element) { if (link == null && x.isHtml("a") && x.hasAttribute("href")) link = x; if (img == null && x.isHtml("img")) img = x }; x = x.parent }
        val t = current ?: return
        val base = n?.document?.url ?: t.page.doc.url   // the document of the node: an iframe's own address, not the page's
        val items = ArrayList<Pair<String, () -> Unit>>()
        link?.let { l ->
            val u = UrlUtil.resolve(base, l.getAttribute("href")!!)
            items.add("Open in new tab" to { newTab(u, select = false); toast("Opened in background") })
            items.add("Open in private tab" to { newTab(u, private = true) })
            items.add("Copy link" to { copy(u) })
            items.add("Share link" to { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u), "Share")) })
            items.add("Download link" to { download(u, "", null) })
        }
        img?.let { i ->
            val u = UrlUtil.resolve(base, i.getAttribute("src") ?: return@let)
            items.add("Open image" to { newTab(u) })
            items.add("Download image" to { download(u, "", null) })
            items.add("Copy image link" to { copy(u) })
        }
        // copy text of the paragraph under the finger
        val textBlock = generateSequence(n) { it.parent }.firstOrNull { it is Element && it.isHtml("p", "li", "td", "h1", "h2", "h3", "h4", "pre", "blockquote", "div", "span", "a") } as? Element
        if (textBlock != null) items.add("Copy text" to { copy(textBlock.textContent.trim().replace(Regex("\\s+"), " ")) })
        if (items.isEmpty()) return
        AlertDialog.Builder(this).setTitle(link?.let { UrlUtil.resolve(base, it.getAttribute("href")!!) }?.take(120)).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun copy(s: String) { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", s)); toast("Copied") }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun download(url: String, mime: String, disposition: String?) {
        try {
            val name = disposition?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").find(it)?.groupValues?.get(1) } ?: url.substringBefore('?').substringAfterLast('/').ifEmpty { "download" }
            val req = DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, java.net.URLDecoder.decode(name, "UTF-8"))
                .addRequestHeader("User-Agent", http.userAgent)
            cookies.header(url)?.let { req.addRequestHeader("Cookie", it) }
            if (mime.isNotEmpty()) req.setMimeType(mime)
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            toast("Downloading $name")
        } catch (e: Exception) { toast("Download failed: ${e.message}") }
    }

    // ------------------------------------------------------------------ find in page
    private var findMatches: List<Highlight> = emptyList()
    private var findIndex = 0
    private fun openFind() { findBar.visibility = View.VISIBLE; findText.requestFocus(); (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(findText, 0) }
    private fun closeFind() { findBar.visibility = View.GONE; hideKeyboard(findText); pageView.highlights = emptyList(); pageView.invalidate() }
    private fun find(q: String) {
        val t = current ?: return
        val out = ArrayList<Highlight>()
        if (q.length >= 1) {
            val root = t.page.doc.documentElement
            fun walk(n: Node) {
                if (n is Element && n.isHtml("script", "style", "head", "noscript", "template")) return
                if (n is Text) { var i = n.data.indexOf(q, ignoreCase = true); while (i >= 0 && out.size < 1000) { out.add(Highlight(n, i, i + q.length, 0x88FFEB3B.toInt())); i = n.data.indexOf(q, i + q.length, ignoreCase = true) } }
                for (c in n.children) walk(c)
            }
            try { root?.let { walk(it) } } catch (e: RuntimeException) {}   // page scripts may change the DOM meanwhile: keep what was found
        }
        findMatches = out; findIndex = 0
        findStep(0)
    }
    private fun findStep(d: Int) {
        if (findMatches.isEmpty()) { findCount.text = "0/0"; pageView.highlights = emptyList(); pageView.invalidate(); return }
        findIndex = (findIndex + d + findMatches.size) % findMatches.size
        val h = findMatches[findIndex]
        pageView.highlights = findMatches.mapIndexed { i, x -> if (i == findIndex) Highlight(x.node, x.start, x.end, 0xFFFF9632.toInt()) else x }
        findCount.text = "${findIndex + 1}/${findMatches.size}"
        (h.node.parent as? Element)?.let { el -> pageView.docPosOf(el)?.let { y -> pageView.scrollToY(y - pageView.viewportHc / 3) } }
        pageView.invalidate()
    }

    // ------------------------------------------------------------------ text input overlay
    private fun startEditing(e: Element) {
        commitEditor()
        val t = current ?: return
        val isArea = e.isHtml("textarea")
        val type = Forms.inputType(e)
        for (i in content.childCount - 1 downTo 0) if (content.getChildAt(i).tag == "palladium-editor") content.removeViewAt(i)
        val ed = EditText(this)
        ed.tag = "palladium-editor"
        ed.setTextColor(Color.BLACK); ed.setHintTextColor(0xFF757575.toInt())
        ed.setText(Forms.value(e))
        ed.setTextSize(TypedValue.COMPLEX_UNIT_PX, (13.333 * pageView.scale).toFloat().coerceAtLeast(12 * dp))
        ed.setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
        ed.background = GradientDrawable().apply { setColor(Color.WHITE); setStroke((2 * dp).toInt(), 0xFF1A73E8.toInt()); cornerRadius = 4 * dp }
        ed.inputType = when {
            isArea -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            type == "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            type == "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            type == "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            type == "tel" -> InputType.TYPE_CLASS_PHONE
            type == "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> InputType.TYPE_CLASS_TEXT
        }
        // `enterkeyhint` (Google's search box sets "search" on its textarea) picks the keyboard's action key; a field with one has no line-break key
        val hint = e.getAttribute("enterkeyhint")?.lowercase()
        val hintAction = when (hint) { "search" -> EditorInfo.IME_ACTION_SEARCH; "go" -> EditorInfo.IME_ACTION_GO; "send" -> EditorInfo.IME_ACTION_SEND; "next" -> EditorInfo.IME_ACTION_NEXT; "done" -> EditorInfo.IME_ACTION_DONE; else -> null }
        if (isArea && hintAction != null) { ed.inputType = InputType.TYPE_CLASS_TEXT; ed.setSingleLine(); ed.imeOptions = hintAction or EditorInfo.IME_FLAG_NO_EXTRACT_UI }
        else if (!isArea) { ed.setSingleLine(); ed.imeOptions = (hintAction ?: if (type == "search") EditorInfo.IME_ACTION_SEARCH else EditorInfo.IME_ACTION_GO) or EditorInfo.IME_FLAG_NO_EXTRACT_UI }
        e.getAttribute("placeholder")?.let { ed.hint = it }
        // Enter (the keyboard's action key or a hardware key): the page's key handlers see it first, then a text field submits its form and a text area gets a line break
        val enterDone = { t.setValue(e, ed.text.toString()); t.pressEnter(e) { val at = ed.selectionStart.coerceAtLeast(0); ed.text.insert(at, "\n") } }
        ed.setOnEditorActionListener { _, action, ev ->
            if (action != EditorInfo.IME_ACTION_NONE || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (ev != null && ev.action != KeyEvent.ACTION_DOWN) return@setOnEditorActionListener true
                enterDone(); true
            } else false
        }
        if (isArea && hintAction == null) ed.setOnKeyListener { _, keyCode, ev -> if (keyCode == KeyEvent.KEYCODE_ENTER) { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) enterDone(); true } else false }
        ed.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { t.userInput(e, s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        editor = ed; editing = e
        pageView.hideFocusedControl = true
        platform.log("editor: start <${e.tagName} class='${e.getAttribute("class") ?: ""}'> rect=${pageView.screenRectOf(e)?.joinToString(",") { it.toInt().toString() }}")
        content.addView(ed, FrameLayout.LayoutParams(100, 100))
        pageView.ensureVisible(e)
        updateEditorPosition()
        ed.requestFocus()
        ed.setSelection(ed.text.length)
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(ed, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun updateEditorPosition() {
        val ed = editor ?: return; val e = editing ?: return
        val r = pageView.screenRectOf(e) ?: return
        val lp = ed.layoutParams as FrameLayout.LayoutParams
        val left = (pageView.left + r[0]).toInt(); val top = (pageView.top + r[1]).toInt()
        val w = maxOf((40 * dp).toInt(), r[2].toInt()); val h = maxOf((36 * dp).toInt(), r[3].toInt())
        if (lp.leftMargin == left && lp.topMargin == top && lp.width == w && lp.height == h) return
        lp.leftMargin = left; lp.topMargin = top; lp.width = w; lp.height = h
        ed.layoutParams = lp
    }

    private fun commitEditor() {
        val ed = editor ?: return
        editing?.let { it.formValue = ed.text.toString() }
        content.removeView(ed)
        editor = null; editing = null
        pageView.hideFocusedControl = false; pageView.invalidate()
        platform.log("editor: commit")
        current?.relayout()
    }

    // ------------------------------------------------------------------ chrome state
    private fun updateChrome() {
        val t = current ?: return
        val shown = if (t.url == "about:home") "" else t.url
        if (!urlBar.hasFocus() && urlBar.text.toString() != shown) urlBar.setText(shown)   // setText relays out the toolbar: only on a change
        backBtn.alpha = if (t.canGoBack) 1f else 0.35f
        fwdBtn.alpha = if (t.canGoForward) 1f else 0.35f
        reloadBtn.text = if (t.loading) "✕" else "⟳"
        tabsBtn.text = tabs.size.toString()
        progress.visibility = if (t.loading) View.VISIBLE else View.GONE
        progress.progress = t.progress
        urlBar.setTextColor(if (t.private) 0xFF7B1FA2.toInt() else Color.BLACK)
    }

    override fun onBackPressed() {
        val t = current
        when {
            selfTest?.running == true -> selfTest?.stop(SelfTestStop.BACK)
            findBar.visibility == View.VISIBLE -> closeFind()
            editor != null -> { commitEditor(); hideKeyboard(pageView) }
            t != null && t.canGoBack -> t.back()
            t != null && tabs.size > 1 -> closeTab(t)
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------ TabListener (called from worker threads)
    override fun onLoadStarted(tab: Tab, url: String) = ui { if (tab === current) { commitEditor(); closeFindQuiet(); updateChrome(); if (!urlBar.hasFocus()) urlBar.setText(url) } }
    override fun onLoadFinished(tab: Tab) { selfTest?.loadFinished(tab); loadFinishedUi(tab) }
    private fun loadFinishedUi(tab: Tab) = ui {
        if (!tab.private) store.addVisit(tab.url, tab.title)
        if (tab === current) { updateChrome(); pageView.requestLayoutAsync(); pageView.invalidate(); if (tab.lastScrollY == 0.0) pageView.scrollToY(0.0) }
    }
    override fun onLoadFailed(tab: Tab, url: String, error: String) { selfTest?.loadFailed(tab, error); loadFailedUi(tab) }
    private fun loadFailedUi(tab: Tab) = ui { if (tab === current) { updateChrome(); pageView.invalidate() } }
    /** An engine thread ran out of memory: its pages' scripts were stopped and the app goes on (see Memory.threadFault). */
    override fun onOutOfMemory(tab: Tab, where: String) { selfTest?.outOfMemory(tab, where); outOfMemoryUi(tab) }
    private fun outOfMemoryUi(tab: Tab) = ui { if (tab === current) Toast.makeText(this, "Not enough memory: this page was stopped", Toast.LENGTH_LONG).show() }
    /** Invalidations arrive from page scripts (up to once per frame), image loads and the loader: at most one is waiting on the UI thread. */
    private val invalidatePosted = java.util.concurrent.atomic.AtomicBoolean()
    override fun onInvalidate(tab: Tab) {
        if (!invalidatePosted.compareAndSet(false, true)) return
        main.post { invalidatePosted.set(false); if (current != null) { pageView.requestLayoutAsync(); pageView.invalidate(); updateEditorPosition(); updateChrome() } }
    }
    /** A video frame or the media controls changed the picture: draw again, without laying the page out (at most one is waiting on the UI thread). */
    private val repaintPosted = java.util.concurrent.atomic.AtomicBoolean()
    override fun onRepaint(tab: Tab) {
        if (!repaintPosted.compareAndSet(false, true)) return
        main.post { repaintPosted.set(false); if (current === tab) pageView.invalidate() }
    }
    private val progressPosted = java.util.concurrent.atomic.AtomicBoolean()
    override fun onProgress(tab: Tab) {
        if (!progressPosted.compareAndSet(false, true)) return
        main.post { progressPosted.set(false); current?.let { t -> progress.visibility = if (t.loading) View.VISIBLE else View.GONE; progress.progress = t.progress } }
    }
    override fun onOpenInNewTab(tab: Tab, url: String) = ui { newTab(url, private = tab.private) }
    override fun onDownload(tab: Tab, url: String, mime: String, disposition: String?) = ui { download(url, mime, disposition) }
    override fun onExternalUrl(tab: Tab, url: String) = ui {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) } catch (e: Exception) { toast("No app can open this link") }
    }
    override fun onFocusInput(tab: Tab, e: Element?) = ui { if (tab === current) { if (e != null) startEditing(e) else { commitEditor(); hideKeyboard(pageView) } } }
    override fun onSelectRequested(tab: Tab, e: Element) = ui {
        val opts = Forms.options(e)
        val cur = Forms.selectedOptions(e).firstOrNull()?.let { opts.indexOf(it) } ?: 0
        AlertDialog.Builder(this).setSingleChoiceItems(opts.map { it.textContent.trim().replace(Regex("\\s+"), " ") }.toTypedArray(), cur) { d, i -> tab.selectOption(e, i); d.dismiss() }.show()
    }
    override fun onScrollTo(tab: Tab, y: Double) = ui { if (tab === current) pageView.scrollToY(y) }
    override fun onScrollTo(tab: Tab, x: Double, y: Double) = ui { if (tab === current) pageView.scrollTo(x, y) }
    // page scripts' navigation and history changes arrive on the script thread: the tab is driven from the UI thread
    override fun onScriptAction(tab: Tab, action: () -> Unit) = ui(action)

    private fun closeFindQuiet() { if (findBar.visibility == View.VISIBLE) closeFind() }
    private fun ui(f: () -> Unit) { main.post(f) }

    // ------------------------------------------------------------------ cookies persistence
    private fun persistCookies(list: List<Cookie>) {
        val a = JSONArray()
        for (c in list) if (c.expires != null) a.put(JSONObject().put("n", c.name).put("v", c.value).put("d", c.domain).put("h", c.hostOnly).put("p", c.path).put("e", c.expires).put("s", c.secure).put("o", c.httpOnly).put("ss", c.sameSite))
        store.saveCookies(a.toString())
    }
    private fun restoreCookies() {
        val s = store.cookies() ?: return
        try {
            val a = JSONArray(s)
            cookies.load((0 until a.length()).map { a.getJSONObject(it) }.map { Cookie(it.getString("n"), it.getString("v"), it.getString("d"), it.getBoolean("h"), it.getString("p"), it.optLong("e"), it.getBoolean("s"), it.getBoolean("o"), it.optString("ss", "lax")) })
        } catch (e: Exception) {}
    }

    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); onViewportChanged() }

    companion object {
        private var diskLog: DiskLog? = null
        private var watchdog: MainThreadWatchdog? = null
        private var appInfoLogged = false
        private val PRIVATE_LOG_PREFIXES = listOf("load:", "styles:", "scripts:")
        private val URL_PATTERN = Regex("[a-zA-Z][a-zA-Z0-9+.-]*:(//)?[^\\s,;)]+")
        const val DESKTOP_UA = HttpClient.DESKTOP_UA
    }
}
