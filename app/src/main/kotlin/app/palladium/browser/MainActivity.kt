package app.palladium.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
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
import app.palladium.engine.net.NetworkTrace
import app.palladium.engine.page.Profiler
import app.palladium.engine.selftest.SelfTestPlan
import app.palladium.engine.selftest.SelfTestReport
import app.palladium.engine.selftest.SelfTestStop
import app.palladium.engine.selftest.SelfTestOutcome
import app.palladium.engine.paint.Highlight
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity(), TabListener {
    internal lateinit var store: Store
    internal val ui by lazy { Ui(this) }
    internal val platform by lazy { AndroidPlatform() }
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
    internal val cookies = CookieJar()
    /** The cookies of private tabs: in memory only, emptied when the last private tab closes. */
    private val privateCookies = CookieJar()
    /** The disk cache lives in the app's private cache dir (the system may clear it); private tabs use [privateHttp], which keeps nothing. */
    internal val http by lazy { HttpClient(cookies).also { it.cache.dir = java.io.File(cacheDir, "http"); it.acceptLanguage = deviceAcceptLanguage(); it.platformVersion = devicePlatformVersion() } }
    private val privateHttp by lazy { HttpClient(privateCookies).also { it.cacheEnabled = false; it.acceptLanguage = deviceAcceptLanguage(); it.platformVersion = devicePlatformVersion(); if (store.desktopMode) it.userAgent = DESKTOP_UA } }
    /** The Android release as a three-part version (`14` -> `14.0.0`), for `Sec-CH-UA-Platform-Version`. */
    private fun devicePlatformVersion(): String = android.os.Build.VERSION.RELEASE.let { r -> r + ".0".repeat(maxOf(0, 2 - r.count { it == '.' })) }
    /** `Accept-Language` from the device's language list (`ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7`); `navigator.languages` reads the same. */
    /** The msg/emsg, line and script of a page's jserror beacon URL. */
    private fun selfTestReport(u: String): String = u.substringAfter('?', "").split('&').filter { it.substringBefore('=') in setOf("msg", "emsg", "line", "script", "srcpg") }.joinToString(" ") { k -> k.substringBefore('=') + "=" + try { java.net.URLDecoder.decode(k.substringAfter('='), "UTF-8").take(300) } catch (e: Exception) { k.substringAfter('=').take(300) } }

    private fun deviceAcceptLanguage(): String { val l = resources.configuration.locales; return HttpClient.acceptLanguageFor((0 until l.size()).map { l.get(it).toLanguageTag() }) }
    private val main = Handler(Looper.getMainLooper())

    private val pendingCookies = java.util.concurrent.atomic.AtomicReference<List<Cookie>?>()
    internal val tabs = ArrayList<Tab>()
    internal var current: Tab? = null

    internal lateinit var pageView: PageView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressLine
    private lateinit var homeBtn: ImageView
    private lateinit var pill: LinearLayout
    private lateinit var lockIcon: ImageView
    private lateinit var countBtn: CountButton
    private lateinit var menuBtn: ImageView
    private lateinit var topBar: LinearLayout
    internal lateinit var root: FrameLayout
    private lateinit var browser: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var newTabView: NewTabView
    private lateinit var privateHomeView: PrivateHomeView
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
        // dev tools only (BuildConfig.DEV_TOOLS): the diagnostics log file and the stall watchdog; a release build has neither
        if (BuildConfig.DEV_TOOLS) platform.diskLog = diskLog ?: DiskLog(filesDir).also { diskLog = it }
        if (platform.media == null) platform.media = AndroidMediaPlatform(applicationContext) { platform.log(it) }
        if (BuildConfig.DEV_TOOLS && watchdog == null) watchdog = MainThreadWatchdog { platform.log(it) }.also { it.start() }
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

    internal fun startSelfTest() {
        if (selfTest?.running == true) { toast("A self-test is already running"); return }
        val t = current ?: return
        if (t.private) { toast("The self-test can't run in a private tab"); return }
        val plan = SelfTestPlan.parse(SelfTestFiles.readPlan(this))
        val note = plan.buildNote.substringBefore("EARLIER NOTES OF THIS PLAN:").trim()
        val message = buildString {
            append("Plan: ${plan.name}")
            if (plan.version.isNotEmpty()) append(" (version ${plan.version})")
            if (BuildConfig.BUILD_NUMBER.isNotEmpty()) append("\nBuild #${BuildConfig.BUILD_NUMBER}")
            append("\n${plan.steps.size} steps")
            if (note.isNotEmpty()) append("\n\n$note")
            append("\n\nRuns about ${plan.estimatedMinutes} minutes; turns JavaScript on for the run; don't switch apps.")
            plan.fallbackReason?.let { append("\n\nPlan problem: $it. The built-in baseline will run.") }
        }
        AlertDialog.Builder(this).setTitle("Run the self-test?")
            .setMessage(message)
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
            if (host.contains("google")) platform.log("net: " + NetworkTrace.bounded(l))
            // YouTube: the player, its media requests and their answers (the request line without headers)
            else if (host.contains("youtube.com") || host.contains("googlevideo.com")) platform.log("net: " + (if (u.contains("/youtubei/") && !l.startsWith("  ")) NetworkTrace.bounded(l, 1800) else NetworkTrace.bounded(l.substringBefore(" | "), 300)))
            // Cloudflare's challenge (self-test step "Cloudflare challenge"): every request and answer (method, URL, status, Location, cookie names only; the trace never holds cookie values)
            else if (host == "www.w3.org" || host == "challenges.cloudflare.com") platform.log("net: " + NetworkTrace.bounded(l, 700))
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
        if (i == null || !BuildConfig.DEV_TOOLS) return
        if (i.hasExtra("timescale")) {
            val f = i.getFloatExtra("timescale", 1f).toDouble().coerceIn(1.0, 100.0)
            app.palladium.engine.page.Page.timeScale = f
            platform.log("adb: time scale $f")
        }
        // for screenshots: open a screen at once (tabs, menu, settings, about, history, bookmarks, downloads, private)
        i.getStringExtra("ui_open")?.let { what ->
            i.removeExtra("ui_open")
            main.postDelayed({
                when (what) {
                    "tabs" -> showTabs(); "menu" -> showMenu(); "settings" -> showSettings(); "about" -> AboutScreen.show(this)
                    "history" -> showHistory(); "bookmarks" -> showBookmarks(); "downloads" -> showDownloads()
                    "private" -> newTab(null, private = true)
                    "normal" -> tabs.firstOrNull { !it.private }?.let { selectTab(it) }
                }
            }, 400)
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
        if (!BuildConfig.DEV_TOOLS) { Profiler.enabled = false; return }   // no profiler thread, no device facts in release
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
    private val density get() = resources.displayMetrics.density

    /** The window insets (left, top, right, bottom): bars and keyboard. Screens and sheets follow them through [trackInsets]. */
    internal val insets = IntArray(4)
    private val insetFns = LinkedHashMap<View, (IntArray) -> Unit>()
    internal fun trackInsets(v: View, fn: (IntArray) -> Unit) { insetFns[v] = fn; fn(insets) }
    internal fun untrackInsets(v: View) { insetFns.remove(v) }

    private fun glyphBtn(label: String, desc: String, onClick: () -> Unit): TextView = ui.text(label, 20f, 500, 0xFF444746.toInt()).apply {
        gravity = Gravity.CENTER; contentDescription = desc; minimumWidth = ui.dp(44); minimumHeight = ui.dp(44)
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val pal = palette()
        root = FrameLayout(this)
        browser = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // top bar: home, address bar (lock + URL), tab count, menu
        topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(12), 0, ui.dp(8), ui.dp(8)) }
        homeBtn = ui.iconBtn(R.drawable.ic_home, "Home", pal.icon, pal).apply { setOnClickListener { goHome() } }
        pill = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(16), 0, ui.dp(16), 0); setOnClickListener { urlBar.requestFocus(); (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(urlBar, 0) } }
        lockIcon = ImageView(this).apply { setImageResource(R.drawable.ic_lock); setColorFilter(pal.icon) }
        urlBar = EditText(this).apply {
            setSingleLine(); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); typeface = Inter.get(this@MainActivity, 400)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            hint = "Search or type a web address"; contentDescription = "Address"
            background = null; includeFontPadding = false; setPadding(0, 0, 0, 0)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, action, ev ->
                if (action == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString(), this); true } else false
            }
            // editing shows the whole address; otherwise the host is in full ink and the rest muted
            setOnFocusChangeListener { _, focused ->
                val t = current
                if (focused) { setText(if (t == null || t.url == "about:home" || t.url == "about:blank") "" else t.url); selectAll() }
                else { shownUrl = null; t?.let { setUrlText(it) } }
            }
        }
        urlBar.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol && !urlBar.hasFocus()) { shownUrl = null; current?.let { setUrlText(it) } } }
        pill.addView(lockIcon, LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)))
        pill.addView(urlBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = ui.dp(10) })
        countBtn = CountButton(this).apply { setOnClickListener { showTabs() }; isClickable = true; background = ui.ripple(null, ui.rippleColor(pal), oval = true) }
        menuBtn = ui.iconBtn(R.drawable.ic_menu, "Menu", pal.icon, pal, 20, 36, 44).apply { setOnClickListener { showMenu() } }
        topBar.addView(homeBtn)
        topBar.addView(pill, LinearLayout.LayoutParams(0, ui.dp(44), 1f).apply { leftMargin = ui.dp(4) })
        topBar.addView(countBtn, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { leftMargin = ui.dp(4) })
        topBar.addView(menuBtn, LinearLayout.LayoutParams(ui.dp(36), ui.dp(44)).apply { leftMargin = ui.dp(4) })
        progress = ProgressLine(this)
        content = FrameLayout(this)
        pageView = PageView(this, platform.measurer)
        pageView.log = { platform.log(it) }
        pageView.onLongPressNode = { n, x, y -> longPress(n) }
        pageView.onScrollChanged = { updateEditorPosition() }
        pageView.onPainted = { updateEditorPosition() }
        content.addView(pageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pageView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) onViewportChanged() }
        newTabView = NewTabView(this).apply { visibility = View.GONE }
        privateHomeView = PrivateHomeView(this).apply { visibility = View.GONE }
        content.addView(newTabView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(privateHomeView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // find bar
        findBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; elevation = 4 * dp; setPadding(ui.dp(16), 0, ui.dp(4), 0) }
        findText = EditText(this).apply { setSingleLine(); hint = "Find in page"; imeOptions = EditorInfo.IME_ACTION_SEARCH; background = null; typeface = Inter.get(this@MainActivity, 400); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); includeFontPadding = false }
        findCount = ui.text("", 13f, 500, 0xFF5E5E5E.toInt()).apply { setPadding(ui.dp(8), 0, ui.dp(8), 0) }
        findBar.addView(findText, LinearLayout.LayoutParams(0, ui.dp(48), 1f))
        findBar.addView(findCount)
        findBar.addView(glyphBtn("˄", "Previous") { findStep(-1) })
        findBar.addView(glyphBtn("˅", "Next") { findStep(1) })
        findBar.addView(glyphBtn("✕", "Close") { closeFind() })
        findText.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { find(s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        content.addView(findBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        browser.addView(topBar)
        browser.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(3)))
        browser.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(browser, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        trackInsets(browser) { i -> browser.setPadding(i[0], i[1], i[2], i[3]) }
        // Targeting SDK 35 forces edge-to-edge: keep the toolbar clear of the status/navigation bars and the keyboard.
        @Suppress("DEPRECATION")
        root.setOnApplyWindowInsetsListener { v, wi ->
            insets[0] = wi.systemWindowInsetLeft; insets[1] = wi.systemWindowInsetTop; insets[2] = wi.systemWindowInsetRight; insets[3] = wi.systemWindowInsetBottom
            for (fn in insetFns.values.toList()) fn(insets)
            wi
        }
        setContentView(root)
        lastNight = Colors.isNight(this)
        applyTheme(force = true)
    }

    // ---- theme
    private var applied: Palette? = null
    private var lastNight = false
    private var shownUrl: String? = null
    /** The palette of the current tab: private tabs are always the private look, the rest follow the system's dark mode. */
    internal fun palette(private: Boolean = current?.private == true): Palette = Colors.of(this, private)

    private fun applyTheme(force: Boolean = false) {
        val pal = palette()
        if (!force && pal === applied) return
        applied = pal
        root.setBackgroundColor(pal.bg)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.bg))
        topBar.setBackgroundColor(pal.bg)
        homeBtn.setColorFilter(pal.icon); homeBtn.background = ui.ripple(null, ui.rippleColor(pal), oval = true)
        menuBtn.setColorFilter(pal.icon); menuBtn.background = ui.ripple(null, ui.rippleColor(pal), oval = true)
        countBtn.color = pal.count; countBtn.background = ui.ripple(null, ui.rippleColor(pal), oval = true)
        pill.background = ui.round(pal.pill, 22f)
        urlBar.setTextColor(pal.ink); urlBar.setHintTextColor(pal.faint)
        progress.trackColor = pal.track; progress.fillColor = pal.blue
        findBar.setBackgroundColor(pal.bg)
        findText.setTextColor(pal.ink); findText.setHintTextColor(pal.faint); findCount.setTextColor(pal.muted)
        for (i in 2 until findBar.childCount) (findBar.getChildAt(i) as TextView).setTextColor(pal.icon)
        shownUrl = null
        current?.let { setUrlText(it) }
        refreshHome()
        updateSystemBars()
    }

    /** Status and navigation bar colours and icon shades for what is on top: the open screen, else the browser. */
    internal fun updateSystemBars() {
        val top = screens.lastOrNull()
        val pal = top?.paletteOf?.invoke() ?: palette()
        val bg = if (top != null) pal.bg2 else pal.bg
        window.statusBarColor = bg; window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        run {
            var f = window.decorView.systemUiVisibility
            val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or (if (android.os.Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            f = if (pal.night) f and light.inv() else f or light
            window.decorView.systemUiVisibility = f
        }
    }

    // ---- full-screen pages and sheets over the browser
    internal class ScreenEntry(val view: View, val paletteOf: () -> Palette)
    internal val screens = ArrayList<ScreenEntry>()
    private var sheet: Sheet? = null
    internal fun sheetOpened(s: Sheet) { sheet = s }
    internal fun sheetClosed(s: Sheet) { if (sheet === s) sheet = null }

    internal fun pushScreen(v: View, paletteOf: () -> Palette, bottomInset: Boolean = true, onInsets: (() -> Unit)? = null) {
        hideKeyboard(urlBar); urlBar.clearFocus()
        trackInsets(v) { i -> v.setPadding(i[0], i[1], i[2], if (bottomInset) i[3] else 0); onInsets?.invoke() }
        screens.add(ScreenEntry(v, paletteOf))
        root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        v.alpha = 0f; v.animate().alpha(1f).setDuration(120).start()
        updateSystemBars()
    }

    internal fun popScreen() {
        val e = screens.removeLastOrNull() ?: return
        untrackInsets(e.view); root.removeView(e.view)
        updateSystemBars(); updateChrome(); refreshHome()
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

    /** Navigates the current tab to [input] (an address or search words); [from] is the view whose keyboard to close. */
    internal fun go(input: String, from: View? = null) {
        hideKeyboard(from ?: urlBar); urlBar.clearFocus()
        val t = current ?: newTab(null)
        t.searchTemplate = store.searchEngine
        t.navigate(input)
    }

    internal fun goHome() {
        val t = current ?: return
        val h = store.homePage
        if (h == "about:home") { if (t.url != "about:home") t.load("about:home") } else go(h)
    }

    private fun hideKeyboard(v: View) { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) }

    // ------------------------------------------------------------------ tabs
    internal fun newTab(url: String?, select: Boolean = true, private: Boolean = false): Tab {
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
        // the new tab page is drawn natively over a blank page (see updateHomeOverlay)
        if (url == null || url == "about:home") t.load("about:home") else t.load(t.resolveInput(url))
        if (select) selectTab(t)
        updateChrome()
        return t
    }

    internal fun selectTab(t: Tab) {
        captureThumb(current)
        if (current !== t) closeFindQuiet()
        current = t
        applyVisibility()
        pageView.tab = t
        commitEditor()
        updateChrome()
        refreshHome()
        pageView.scrollToY(t.lastScrollY)
    }

    internal fun closeTab(t: Tab) {
        val i = tabs.indexOf(t)
        if (i < 0) return
        val wasCurrent = current === t
        tabs.remove(t); thumbs.remove(t); t.close()
        if (t.private && tabs.none { it.private }) { privateHttp.storage.clear(); privateCookies.clear() }   // the last private tab is gone: so is what its pages stored
        if (tabs.none { !it.private }) newTab(store.homePage, select = false)   // there is always one normal tab
        if (wasCurrent) {
            val same = tabs.filter { it.private == t.private }
            selectTab(same.lastOrNull { tabs.indexOf(it) < i } ?: same.firstOrNull() ?: tabs.first { !it.private })
        }
        updateChrome()
    }

    internal fun closeAll(private: Boolean) { for (t in tabs.filter { it.private == private }) closeTab(t) }

    internal fun tabTitle(t: Tab): String = if (t.url == "about:home") (if (t.private) "Private tab" else "New tab") else t.title.take(60)

    /** Page pictures for the tab switcher: taken when a tab is left and when the switcher opens. */
    internal val thumbs = HashMap<Tab, Bitmap>()
    internal fun captureThumb(t: Tab?) {
        if (t == null || t !== current || t !in tabs) return
        val v: View = if (t.url == "about:home") (if (t.private) privateHomeView else newTabView) else pageView
        // a start page that was just rebuilt has not been laid out yet: keep the picture taken before
        if (v.width <= 0 || v.height <= 0 || (v !== pageView && (v.visibility != View.VISIBLE || v.isLayoutRequested || (v as? android.view.ViewGroup)?.getChildAt(0)?.isLayoutRequested == true))) return
        try {
            val s = 360f / v.width
            val bmp = Bitmap.createBitmap(360, maxOf(1, (v.height * s).toInt()), Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            c.drawColor(if (v === pageView) Color.WHITE else palette(t.private).bg)
            c.scale(s, s)
            v.draw(c)
            thumbs[t] = bmp
        } catch (e: Throwable) { platform.log("thumbnail failed: $e") }
    }

    private fun showTabs() { TabSwitcher(this).show() }

    // ------------------------------------------------------------------ menu, settings and the pages behind the menu
    private fun showMenu() { if (sheet == null) MenuSheet.show(this) }
    internal fun showSettings() = SettingsScreen.show(this)
    internal fun showHistory() = ListScreen.history(this)
    internal fun showBookmarks() = ListScreen.bookmarks(this)
    internal fun showDownloads() = ListScreen.downloads(this)

    internal fun setJavascript(on: Boolean) { store.javascript = on; for (x in tabs) x.javascriptEnabled = on; current?.reload() }
    internal fun setDarkPages(on: Boolean) { store.darkMode = on; for (x in tabs) x.darkMode = on; current?.reload() }
    internal fun setDesktopSite(on: Boolean) {
        store.desktopMode = on; http.userAgent = if (on) DESKTOP_UA else HttpClient.MOBILE_UA; privateHttp.userAgent = http.userAgent
        onViewportChanged(); current?.reload()
    }
    internal fun clearCookies() { cookies.clear(); http.storage.clear() }

    /** View source: the serialized DOM as plain text in a new tab. */
    internal fun viewSource(src: Tab) {
        Thread { val data = "data:text/plain;charset=utf-8," + java.net.URLEncoder.encode(sourceOf(src), "UTF-8").replace("+", "%20"); main.post { newTab(null, private = src.private).load(data) } }.start()   // a big DOM takes a while to serialize: not on the UI thread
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
            items.add("Download link" to { download(u, "", null, t.private) })
        }
        img?.let { i ->
            val u = UrlUtil.resolve(base, i.getAttribute("src") ?: return@let)
            items.add("Open image" to { newTab(u) })
            items.add("Download image" to { download(u, "", null, t.private) })
            items.add("Copy image link" to { copy(u) })
        }
        // copy text of the paragraph under the finger
        val textBlock = generateSequence(n) { it.parent }.firstOrNull { it is Element && it.isHtml("p", "li", "td", "h1", "h2", "h3", "h4", "pre", "blockquote", "div", "span", "a") } as? Element
        if (textBlock != null) items.add("Copy text" to { copy(textBlock.textContent.trim().replace(Regex("\\s+"), " ")) })
        if (items.isEmpty()) return
        AlertDialog.Builder(this).setTitle(link?.let { UrlUtil.resolve(base, it.getAttribute("href")!!) }?.take(120)).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun copy(s: String) { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", s)); toast("Copied") }
    internal fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun download(url: String, mime: String, disposition: String?, private: Boolean = false) {
        try {
            val name = disposition?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").find(it)?.groupValues?.get(1) } ?: url.substringBefore('?').substringAfterLast('/').ifEmpty { "download" }
            val req = DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, java.net.URLDecoder.decode(name, "UTF-8"))
                .addRequestHeader("User-Agent", http.userAgent)
            (if (private) privateCookies else cookies).header(url)?.let { req.addRequestHeader("Cookie", it) }
            if (mime.isNotEmpty()) req.setMimeType(mime)
            val id = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            if (!private) store.addDownload(id)   // a private tab's download is not listed in our Downloads screen
            toast("Downloading $name")
        } catch (e: Exception) { toast("Download failed: ${e.message}") }
    }

    // ------------------------------------------------------------------ find in page
    private var findMatches: List<Highlight> = emptyList()
    private var findIndex = 0
    internal fun openFind() {
        findBar.visibility = View.VISIBLE
        find(findText.text.toString())
        findText.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(findText, 0)
    }
    private fun closeFind() {
        findBar.visibility = View.GONE; hideKeyboard(findText)
        findMatches = emptyList(); findIndex = 0
        pageView.highlights = emptyList(); pageView.invalidate()
    }
    private fun find(q: String) {
        if (findBar.visibility != View.VISIBLE) return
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
    private fun setUrlText(t: Tab) {
        val shown = if (t.url == "about:home" || t.url == "about:blank") "" else t.url
        if (shown == shownUrl) return
        shownUrl = shown
        val pal = applied ?: palette()
        if (shown.isEmpty()) urlBar.setText("") else {
            val parts = UrlDisplay.split(shown)
            // an editable field does not ellipsize by itself: cut the text to the width that is there
            var text = parts.text
            val avail = urlBar.width - urlBar.paddingLeft - urlBar.paddingRight
            if (avail > 0 && urlBar.paint.measureText(text) > avail) {
                var lo = 1; var hi = text.length
                while (lo < hi) { val mid = (lo + hi + 1) / 2; if (urlBar.paint.measureText(text, 0, mid) + urlBar.paint.measureText("\u2026") <= avail) lo = mid else hi = mid - 1 }
                text = text.substring(0, lo) + "\u2026"
            }
            val sb = android.text.SpannableStringBuilder(text)
            if (sb.length > parts.host.length) sb.setSpan(android.text.style.ForegroundColorSpan(pal.faint), parts.host.length, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            urlBar.setText(sb)
        }
    }

    /** The new tab page and the private start page are views over a blank page: shown while the tab's address is about:home. */
    private fun updateHomeOverlay(t: Tab) {
        val home = t.url == "about:home"
        val pal = applied ?: palette()
        if (home && !t.private) { if (newTabView.visibility != View.VISIBLE) { newTabView.refresh(pal); newTabView.visibility = View.VISIBLE } } else newTabView.visibility = View.GONE
        if (home && t.private) { if (privateHomeView.visibility != View.VISIBLE) { privateHomeView.refresh(pal); privateHomeView.visibility = View.VISIBLE } } else privateHomeView.visibility = View.GONE
    }

    /** Rebuilds the start page that is showing (bookmarks, recent pages and colours may have changed). */
    internal fun refreshHome() {
        val t = current ?: return
        val pal = applied ?: palette()
        if (t.url == "about:home") { if (t.private) privateHomeView.refresh(pal) else newTabView.refresh(pal) }
        updateHomeOverlay(t)
    }

    internal fun updateChrome() {
        val t = current ?: return
        applyTheme()
        val home = t.url == "about:home"
        val barVisible = t.private || !home   // the plain new tab page has its own search box: only the count and menu buttons stay
        val vis = if (barVisible) View.VISIBLE else View.INVISIBLE
        homeBtn.visibility = if (home) View.GONE else vis; pill.visibility = vis   // the private start page shows just the address bar, as in the design
        if (!urlBar.hasFocus()) setUrlText(t)
        val pal = applied ?: palette()
        val (icon, tint) = when {
            t.private -> R.drawable.ic_incognito to pal.accentText
            t.url.startsWith("https://") -> R.drawable.ic_lock to pal.icon
            t.url.startsWith("http://") -> R.drawable.ic_lock_open to pal.faint
            else -> R.drawable.ic_search to pal.icon
        }
        if (lockIcon.tag != icon) { lockIcon.tag = icon; lockIcon.setImageResource(icon); lockIcon.contentDescription = when (icon) { R.drawable.ic_lock -> "Secure connection"; R.drawable.ic_lock_open -> "Connection not secure"; R.drawable.ic_incognito -> "Private tab"; else -> null } }
        lockIcon.setColorFilter(tint)
        countBtn.count = tabs.count { it.private == t.private }
        progress.active = t.loading; progress.progress = t.progress
        updateHomeOverlay(t)
    }

    override fun onBackPressed() {
        val t = current
        when {
            selfTest?.running == true -> selfTest?.stop(SelfTestStop.BACK)
            sheet != null -> sheet?.dismiss()
            screens.isNotEmpty() -> popScreen()
            findBar.visibility == View.VISIBLE -> closeFind()
            editor != null -> { commitEditor(); hideKeyboard(pageView) }
            urlBar.hasFocus() -> { urlBar.clearFocus(); hideKeyboard(urlBar) }
            t != null && t.canGoBack -> t.back()
            t != null && (t.private || tabs.count { !it.private } > 1) -> closeTab(t)
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------ TabListener (called from worker threads)
    override fun onLoadStarted(tab: Tab, url: String) = ui { if (tab === current) { commitEditor(); closeFindQuiet(); updateChrome() } }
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
        main.post { progressPosted.set(false); current?.let { t -> progress.active = t.loading; progress.progress = t.progress } }
    }
    override fun onOpenInNewTab(tab: Tab, url: String) = ui { newTab(url, private = tab.private) }
    override fun onDownload(tab: Tab, url: String, mime: String, disposition: String?) = ui { download(url, mime, disposition, tab.private) }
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onViewportChanged()
        val night = Colors.isNight(this)
        if (night != lastNight) {   // the system switched between light and dark: open screens are closed and the chrome is coloured again
            lastNight = night
            sheet?.dismiss()
            while (screens.isNotEmpty()) popScreen()
            applyTheme(force = true)
        }
    }

    companion object {
        private var diskLog: DiskLog? = null
        private var watchdog: MainThreadWatchdog? = null
        private var appInfoLogged = false
        private val PRIVATE_LOG_PREFIXES = listOf("load:", "styles:", "scripts:")
        private val URL_PATTERN = Regex("[a-zA-Z][a-zA-Z0-9+.-]*:(//)?[^\\s,;)]+")
        const val DESKTOP_UA = HttpClient.DESKTOP_UA
    }
}

