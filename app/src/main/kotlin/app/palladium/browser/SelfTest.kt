package app.palladium.browser

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.palladium.engine.browser.Tab
import app.palladium.engine.css.CssParser
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.page.Page
import app.palladium.engine.selftest.MemoryFixture
import app.palladium.engine.selftest.SelfTestHost
import app.palladium.engine.selftest.SelfTestOutcome
import app.palladium.engine.selftest.SelfTestPlan
import app.palladium.engine.selftest.SelfTestReport
import app.palladium.engine.selftest.SelfTestRunner
import app.palladium.engine.selftest.SelfTestStop
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tracks the page shown at each step's end while letting the collector reclaim it normally. */
internal class SelfTestPageHistory {
    private class Observation(shownPage: Page) {
        val page = WeakReference(shownPage)
        val document: WeakReference<Document> = WeakReference(shownPage.doc)
        val realm = shownPage.scriptRealmForDiagnostics()?.let { WeakReference(it) }
    }

    private val observations = LinkedHashMap<Int, Observation>()

    fun record(stepIndex: Int, page: Page): String {
        val previousPages = ArrayList<Int>()
        val previousDocuments = ArrayList<Int>()
        val previousRealms = ArrayList<Int>()
        val samePage = ArrayList<Int>()
        val entries = observations.iterator()
        while (entries.hasNext()) {
            val (index, observation) = entries.next()
            val previousPage = observation.page.get()
            if (previousPage === page) { samePage.add(index); continue }
            val documentPresent = observation.document.get() != null
            val realmPresent = observation.realm?.get() != null
            if (previousPage != null) previousPages.add(index)
            if (documentPresent) previousDocuments.add(index)
            if (realmPresent) previousRealms.add(index)
            if (previousPage == null && !documentPresent && !realmPresent) entries.remove()
        }
        observations[stepIndex] = Observation(page)
        fun indexes(steps: List<Int>) = steps.joinToString(", ").ifEmpty { "none" }
        return "earlier steps with uncleared weak refs (page ${indexes(previousPages)} | document ${indexes(previousDocuments)} | realm ${indexes(previousRealms)}); " +
            "earlier steps with the same page ${indexes(samePage)}"
    }
}

/** Where the self-test keeps its files (private app storage): the current run's report and screenshots, and the zip made from them. */
object SelfTestFiles {
    fun dir(c: Context): File = File(c.filesDir, "selftest").also { it.mkdirs() }
    fun runDir(c: Context): File = File(dir(c), "run").also { it.mkdirs() }
    fun reportFile(c: Context): File = File(runDir(c), "report.txt")
    /** JavaScript's setting from before the run: written at the start, deleted at the end, so a killed run's setting is restored at the next start. */
    private fun previousJs(c: Context): File = File(runDir(c), "previous-javascript.txt")

    fun readPlan(c: Context): String? = try { c.assets.open("selftest/plan.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null }

    fun clearRun(c: Context) {
        runDir(c).listFiles()?.forEach { it.delete() }
        dir(c).listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
    }

    fun rememberJavascript(c: Context, on: Boolean) { try { previousJs(c).writeText(on.toString()) } catch (e: Exception) {} }
    fun forgetJavascript(c: Context) { previousJs(c).delete() }
    /** After a run that was killed: JavaScript goes back to what the user had. */
    fun restoreJavascript(c: Context, store: Store) {
        val f = previousJs(c)
        if (!f.exists()) return
        try { store.javascript = f.readText().trim() == "true" } catch (e: Exception) {}
        f.delete()
    }

    fun zipName(timeMs: Long) = "palladium-selftest-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(timeMs)) + ".zip"

    fun lastZip(c: Context): File? = dir(c).listFiles { f -> f.name.startsWith("palladium-selftest-") && f.name.endsWith(".zip") }?.maxByOrNull { it.lastModified() }

    /** report.txt and the JPEGs of the run in one zip (inside a folder of the same name). */
    fun makeZip(c: Context, name: String): File {
        dir(c).listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
        val out = File(dir(c), name)
        val base = name.removeSuffix(".zip")
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(out)).use { z ->
            for (f in runDir(c).listFiles().orEmpty().sortedBy { it.name }) {
                if (!f.isFile || f.name == "previous-javascript.txt") continue
                z.putNextEntry(java.util.zip.ZipEntry(base + "/" + f.name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return out
    }

    /** The zip of the last run, made now if the run ended before it was (or it was deleted). Null if there is no report. */
    fun ensureZip(c: Context): File? {
        lastZip(c)?.let { return it }
        val r = reportFile(c)
        if (!r.exists()) return null
        return try { makeZip(c, zipName(r.lastModified())) } catch (e: Exception) { null }
    }
}

/** The dialogs of the self-test: the result (also for the last report and for a run that was cut short) with Share and Copy summary. */
object SelfTestUi {
    fun showResult(a: Activity, title: String, intro: String, report: String, zip: File?) {
        val summary = SelfTestReport.summaryOf(report)
        val pad = (12 * a.resources.displayMetrics.density).toInt()
        val tv = TextView(a).apply {
            text = if (intro.isEmpty()) summary else intro + "\n\n" + summary
            textSize = 11f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(a).setTitle(title).setView(ScrollView(a).apply { addView(tv) })
            .setPositiveButton("Share") { _, _ -> share(a, zip, summary) }
            .setNeutralButton("Copy summary") { _, _ ->
                (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("self-test summary", summary))
                Toast.makeText(a, "Summary copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null).show()
    }

    fun share(a: Activity, zip: File?, summary: String) {
        val send = Intent(Intent.ACTION_SEND)
        if (zip != null) {
            val uri = Uri.parse("content://" + a.packageName + ".selftest/" + zip.name)
            send.setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, zip.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(zip.name, uri)
        } else {
            send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, summary)   // the zip could not be made: the summary still goes
        }
        a.startActivity(Intent.createChooser(send, "Share self-test report"))
    }

    fun showLast(a: Activity) {
        val f = SelfTestFiles.reportFile(a)
        if (!f.exists()) { Toast.makeText(a, "No self-test report yet", Toast.LENGTH_SHORT).show(); return }
        val text = try { f.readText() } catch (e: Exception) { Toast.makeText(a, "The report could not be read", Toast.LENGTH_SHORT).show(); return }
        showResult(a, "Last self-test report", "", text, SelfTestFiles.ensureZip(a))
    }
}

/**
 * One self-test run in the current tab: the Android side of [SelfTestRunner]. It is the runner's host (loads, screenshots, actions, the
 * report file), shows the banner with a Stop button, and turns JavaScript on for the run. UI thread, except the `loadFinished`,
 * `loadFailed` and `outOfMemory` calls, which the tab's listener makes from any thread.
 */
class SelfTestController(
    private val activity: Activity,
    val tab: Tab,
    private val pageView: PageView,
    private val platform: AndroidPlatform,
    private val store: Store,
    private val allTabs: () -> List<Tab>,
    private val content: FrameLayout,
    plan: SelfTestPlan,
    private val hideTab: (Tab, Boolean) -> Unit,
    private val onDone: (SelfTestOutcome, File?) -> Unit,
    /** Text typed by a plan goes around the native editor the app shows over a focused field: the editor must take it over, or it would write its older text back when it closes. */
    private val syncEditor: (Element) -> Unit = {},
) : SelfTestHost {
    private val main = Handler(Looper.getMainLooper())
    private val dp = activity.resources.displayMetrics.density
    private val previousJs = store.javascript
    private val pageHistory = SelfTestPageHistory()
    private var startedWall = 0L
    private val bannerText = TextView(activity).apply { setTextColor(Color.WHITE); setTextSize(13f) }
    private val banner = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0xDD202124.toInt()); elevation = 8 * dp
        val p = (10 * dp).toInt(); setPadding(p, p / 2, p, p / 2)
    }
    private val runner: SelfTestRunner = SelfTestRunner(plan, this, BuildConfig.GIT_COMMIT, meta(),
        { s -> bannerText.text = s }, { o -> finished(o) },
        Math.round(60_000L * app.palladium.engine.page.Page.timeScale))
    private val tickRunnable = object : Runnable {
        override fun run() { runner.tick(); if (runner.running) main.postDelayed(this, 250L) }
    }

    val running: Boolean get() = runner.running

    private fun meta(): List<String> {
        val rt = Runtime.getRuntime()
        return listOfNotNull(
            BuildConfig.BUILD_NUMBER.takeIf { it.isNotEmpty() }?.let { "build number: $it" },
            "desktop mode: " + (if (store.desktopMode) "on" else "off") + " (as the user has it)",
            "JavaScript before the run: " + (if (previousJs) "on" else "off") + " (on for the run, restored at the end)",
            "profile slow loads: " + (if (store.profiler) "on" else "off (no profile: lines)"),
            "time scale: " + app.palladium.engine.page.Page.timeScale + (if (app.palladium.engine.page.Page.timeScale == 1.0) " (a phone's pace)" else " (slow device: budgets, waits and plan times multiplied)"),
            "dark pages: " + (if (store.darkMode) "on" else "off"),
            "device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE + " (API " + android.os.Build.VERSION.SDK_INT + ")",
            "viewport: " + pageView.deviceCssWidth().toInt() + " x " + pageView.deviceCssHeight().toInt() + " CSS px, density " + dp + ", " + rt.availableProcessors() + " cores, heap limit " + (rt.maxMemory() shr 20) + " MB",
            "tabs before the run: ${tabCounts()}",
        )
    }

    fun start() {
        SelfTestFiles.clearRun(activity)
        SelfTestFiles.rememberJavascript(activity, previousJs)
        store.javascript = true
        for (t in allTabs()) t.javascriptEnabled = true
        startedWall = System.currentTimeMillis()
        bannerText.setPadding(0, 0, (12 * dp).toInt(), 0)
        val stopBtn = TextView(activity).apply {
            text = "STOP"; setTextColor(0xFFFF8A80.toInt()); setTypeface(typeface, Typeface.BOLD); setTextSize(13f)
            val p = (10 * dp).toInt(); setPadding(p, p / 2, p, p / 2)
            setOnClickListener { stop(SelfTestStop.USER) }
        }
        banner.addView(bannerText)
        banner.addView(stopBtn)
        content.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        platform.logSink = { line -> runner.onLogLine(line) }
        platform.log("self-test: started")
        runner.start()
        main.postDelayed(tickRunnable, 250L)
    }

    fun stop(reason: SelfTestStop) = runner.stop(reason)
    fun loadFinished(t: Tab) { if (t === tab) runner.onLoadFinished() }
    fun loadFailed(t: Tab, error: String) { if (t === tab) runner.onLoadFailed(error) }
    fun outOfMemory(t: Tab, where: String) { if (t === tab) runner.onOutOfMemory(where) }

    private fun finished(o: SelfTestOutcome) {
        main.removeCallbacks(tickRunnable)
        platform.logSink = null
        content.removeView(banner)
        store.javascript = previousJs
        for (t in allTabs()) t.javascriptEnabled = previousJs
        SelfTestFiles.forgetJavascript(activity)
        val name = SelfTestFiles.zipName(startedWall)
        Thread {
            val zip = try { SelfTestFiles.makeZip(activity, name) } catch (e: Throwable) { null }
            main.post { onDone(o, zip) }
        }.start()
    }

    // ------------------------------------------------------------------ SelfTestHost
    override fun uptimeMs(): Long = SystemClock.uptimeMillis()
    override fun wallClockMs(): Long = System.currentTimeMillis()
    override fun startLoad(url: String) {
        tab.javascriptEnabled = true
        if (url == MemoryFixture.URL) tab.load(url, localHtml = MemoryFixture::html) else tab.load(url)
    }
    override fun startLoadFrom(url: String, referrer: String) { tab.javascriptEnabled = true; tab.load(url, referrer = referrer) }
    override fun heapUsedMb(): Long { val rt = Runtime.getRuntime(); return (rt.totalMemory() - rt.freeMemory()) shr 20 }
    override fun heapMaxMb(): Long = Runtime.getRuntime().maxMemory() shr 20

    private fun tabCounts(): String {
        val tabs = allTabs()
        return "${tabs.size} open, ${tabs.count { !it.visible }} hidden"
    }

    override fun stepMemoryDiagnostics(stepIndex: Int): String =
        "tabs ${tabCounts()}; ${pageHistory.record(stepIndex, tab.page)}"

    override fun saveReport(text: String) {
        try {
            val f = SelfTestFiles.reportFile(activity)
            val tmp = File(f.parentFile, "report.txt.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) f.writeText(text)
        } catch (e: Throwable) { platform.log("self-test: could not write the report: $e") }
    }

    /** What the user sees of the page now (the PageView's frame, not the whole page), at most 1280 px wide, JPEG quality 80. */
    override fun screenshot(fileName: String): Boolean {
        if (pageView.tab !== tab) return false
        val w = pageView.width; val h = pageView.height
        if (w <= 0 || h <= 0) return false
        val s = if (w > 1280) 1280f / w else 1f
        val bmp = try { Bitmap.createBitmap(maxOf(1, (w * s).toInt()), maxOf(1, (h * s).toInt()), Bitmap.Config.ARGB_8888) } catch (e: Throwable) { platform.log("self-test: screenshot failed: $e"); return false }
        try {
            val canvas = Canvas(bmp)
            canvas.scale(s, s)
            pageView.draw(canvas)
            File(SelfTestFiles.runDir(activity), fileName).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            return true
        } catch (e: Throwable) {
            platform.log("self-test: screenshot failed: $e")
            return false
        } finally { bmp.recycle() }
    }

    override fun reload(): String { tab.reload(); return "reloading" }
    override fun back(): String = if (tab.canGoBack) { tab.back(); "went back" } else "skipped: nothing to go back to"
    override fun setHidden(hidden: Boolean): String { hideTab(tab, hidden); return if (hidden) "tab hidden (page timers paused)" else "tab shown again" }

    private fun maxScroll(): Double = maxOf(0.0, pageView.contentHeight() - pageView.viewportHc)
    override fun scrollBy(px: Int): String { pageView.scrollToY(pageView.scrollYc + px); return "scrolled to y=${pageView.scrollYc.toInt()} of ${maxScroll().toInt()}" }
    override fun scrollToFraction(fraction: Double): String { pageView.scrollToY(maxScroll() * fraction); return "scrolled to y=${pageView.scrollYc.toInt()} of ${maxScroll().toInt()}" }
    override fun currentUrl(): String = tab.url
    override fun pageSummary(): String = "${tab.url} | title: ${tab.title}"
    override fun viewportDiagnostics(): String {
        fun size(w: Double, h: Double) = "${w.toInt()} x ${h.toInt()}"
        val page = tab.page
        val view = size(pageView.deviceCssWidth(), pageView.deviceCssHeight())
        val device = size(page.deviceWidth, page.deviceHeight)
        val layout = page.tree?.engine?.env?.let { "${size(it.vw, it.vh)} (built for ${size(it.deviceW, it.deviceH)})" } ?: "pending"
        return "view $view, page device $device, page layout $layout CSS px"
    }
    override fun scriptsLive(): String = "scripts " + (if (tab.scriptsBusy) "still live (timers or frames pending)" else "not busy (no timers or frames pending)") + ", tab visible " + tab.visible

    override fun tapSelector(selectors: List<String>): String = tapSelectorAt(selectors, 0.5, 0.5)

    override fun tapSelectorAt(selectors: List<String>, fx: Double, fy: Double): String =
        tapMatching(selectors, fx, fy, mediaPlay = false)

    override fun tapMediaPlay(selectors: List<String>): String = tapMatching(selectors, 0.5, 0.5, mediaPlay = true)

    private fun tapMatching(selectors: List<String>, fx: Double, fy: Double, mediaPlay: Boolean): String {
        if (tab.page.doc.documentElement == null) return "no document"
        val action = if (mediaPlay) "tap-media-play" else "tap-selector"
        var missed: String? = null
        for (sel in selectors) {
            for (el in matchesAcrossFrames(sel).take(4)) {
                pageView.ensureVisible(el)
                val target = if (mediaPlay) pageView.selfTestMediaPlayTarget(el) else pageView.selfTestTarget(el, fx, fy)
                if (target == null) {
                    if (missed == null) missed = if (mediaPlay) "skipped '$sel': no visible Play control hit"
                    else "skipped '$sel': no visible point hit the selected element or a descendant"
                    // Media pages contain multiple samples. Only the first is part of the test.
                    if (el.localName == "video" || el.localName == "audio") break
                    continue
                }
                val at = "(${(target.x * pageView.scale).toInt()},${(target.y * pageView.scale).toInt()})"
                tab.click(target.node, "$at y=${pageView.scrollYc.toInt()} [self-test $action $sel]")
                val hitNote = when {
                    mediaPlay -> "hit Play"
                    target.node === el -> "hit the element"
                    else -> "hit a descendant"
                }
                return "tapped <${el.localName}${el.getAttribute("class")?.let { " class=" + it.take(40) } ?: ""}> matching '$sel' at $at, $hitNote (the tap: line follows in the log)"
            }
        }
        return missed ?: "no element matched $selectors"
    }

    override fun typeText(selectors: List<String>, text: String): String {
        if (tab.page.doc.documentElement == null) return "no document"
        for (sel in selectors) {
            val el = matchesAcrossFrames(sel).firstOrNull() ?: continue
            pageView.ensureVisible(el)
            tab.typeInto(el, text)
            main.post { syncEditor(el) }   // after the focus callback that opens the editor
            return "typed '$text' into <${el.localName}${el.getAttribute("name")?.let { " name=$it" } ?: ""}> matching '$sel'"
        }
        return "no element matched $selectors"
    }

    override fun pressKey(key: String): String {
        val f = tab.focused ?: return "skipped: no field has focus"
        if (key != "Enter") return "skipped: only Enter is supported"
        tab.pressEnter(f)
        return "pressed Enter in <${f.localName}${f.getAttribute("name")?.let { " name=$it" } ?: ""}> (the key: and tap: lines follow in the log)"
    }

    /**
     * A selector that may reach into iframes: `iframe[title*=reCAPTCHA] >>> #recaptcha-anchor`. Every part but the last finds an iframe in the document
     * the parts before it led to; the last finds the element in that frame's document. Without `>>>` it is [find] in the page.
     */
    private fun matchesAcrossFrames(sel: String): Sequence<Element> {
        var page = tab.page
        val parts = sel.split(">>>").map { it.trim() }
        for (part in parts.dropLast(1)) {
            val frame = find(page.doc.documentElement?.deepDescendants() ?: return emptySequence(), part).firstOrNull() ?: return emptySequence()
            page = page.frames.forElement(frame)?.page ?: return emptySequence()
        }
        return find(page.doc.documentElement?.deepDescendants() ?: return emptySequence(), parts.last())
    }

    /** `text=Learn` (a button or link with exactly that text), `tag=name`, `part=name`, or a CSS selector matched against each element (shadow trees included). */
    private fun find(all: Sequence<Element>, sel: String): Sequence<Element> {
        if (sel.startsWith("text=")) { val t = sel.substring(5); return all.filter { (it.localName == "button" || it.localName == "a") && it.textContent.trim() == t } }
        if (sel.startsWith("tag=")) return all.filter { it.localName == sel.substring(4) }
        if (sel.startsWith("part=")) return all.filter { (it.getAttribute("part") ?: "").split(' ').contains(sel.substring(5)) }
        val list = try { CssParser.parseSelectorList(sel) } catch (e: Exception) { emptyList() }
        if (list.isEmpty()) return emptySequence()
        return all.filter { e -> list.any { it.matches(e) } }
    }
}
