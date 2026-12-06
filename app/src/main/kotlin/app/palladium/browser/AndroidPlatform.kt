package app.palladium.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.Log
import app.palladium.engine.font.WebFontKey
import app.palladium.engine.layout.FontSpec
import app.palladium.engine.layout.ImageInfo
import app.palladium.engine.layout.MeasureCache
import app.palladium.engine.layout.MeasureStats
import app.palladium.engine.layout.TextMeasurer
import app.palladium.engine.page.Platform
import java.util.concurrent.ConcurrentHashMap

class AndroidMeasurer : TextMeasurer {
    private val paints = ConcurrentHashMap<FontSpec, Paint>()
    /** Widths and metrics per font: each measureText/getFontMetrics is a JNI call (the latter allocates too), made once per word and font. */
    private val cache = MeasureCache({ text, font -> paintFor(font).measureText(text).toDouble() },
        { font -> val m = paintFor(font).fontMetrics; doubleArrayOf(-m.ascent.toDouble(), m.descent.toDouble()) })

    /** The platform font a family name stands for (generic keywords and the common named families), or null for any other name. */
    private fun systemFamily(l: String): Typeface? = when (l) {
        "serif", "times", "times new roman", "georgia", "cambria" -> Typeface.SERIF
        "sans-serif", "system-ui", "-apple-system", "blinkmacsystemfont", "arial", "helvetica", "helvetica neue", "roboto", "segoe ui", "ui-sans-serif", "verdana", "tahoma", "noto sans" -> Typeface.SANS_SERIF
        "monospace", "courier", "courier new", "ui-monospace", "menlo", "consolas", "monaco", "sfmono-regular", "roboto mono" -> Typeface.MONOSPACE
        "cursive" -> Typeface.create("cursive", Typeface.NORMAL)
        else -> null
    }

    fun typeface(f: FontSpec): Typeface {
        f.families.firstOrNull()?.let { fam -> WebFontKey.parse(fam)?.let { k -> webTypeface(fam, k)?.let { return it } } }
        var base = Typeface.SANS_SERIF
        for (n in f.families) {
            val t = systemFamily(n.lowercase())
            if (t != null) { base = t; break }
        }
        return if (Build.VERSION.SDK_INT >= 28) Typeface.create(base, f.weight.coerceIn(1, 1000), f.italic)
        else Typeface.create(base, (if (f.weight >= 600) Typeface.BOLD else 0) or (if (f.italic) Typeface.ITALIC else 0))
    }

    /**
     * Web fonts: the engine hands over a validated TrueType/OpenType file (it decodes WOFF and WOFF2 itself) under an id; specs whose first
     * family is a [WebFontKey] naming that id use it. The bytes go to a private temp file (`java.io.tmpdir` is the app's cache directory on
     * Android) that `Typeface.Builder` (API 26) maps; the file is deleted when the page closes.
     */
    private val webFiles = ConcurrentHashMap<Long, java.io.File>()
    private val webFaces = ConcurrentHashMap<String, Typeface>()
    init {   // files left by an earlier process that was killed with pages open
        try { java.io.File(System.getProperty("java.io.tmpdir") ?: "").listFiles { _, n -> n.startsWith("webfont") && n.endsWith(".ttf") }?.forEach { it.delete() } } catch (e: Throwable) {}
    }

    override fun registerFont(id: Long, sfnt: ByteArray): Boolean = try {
        val file = java.io.File.createTempFile("webfont", ".ttf")
        file.writeBytes(sfnt)
        if (Typeface.Builder(file).build() == null) { file.delete(); false } else { webFiles[id] = file; true }
    } catch (e: Throwable) { false }

    override fun unregisterFont(id: Long) {
        webFiles.remove(id)?.delete()
        webFaces.keys.removeAll { WebFontKey.parse(it)?.id == id }
        paints.keys.removeAll { f -> f.families.firstOrNull()?.let { WebFontKey.parse(it)?.id } == id }
    }

    override fun hasLocalFont(name: String): Boolean = systemFamily(name.lowercase()) != null

    private fun webTypeface(family: String, k: WebFontKey): Typeface? = webFaces.getOrPut(family) {
        val file = webFiles[k.id] ?: return null
        val b = Typeface.Builder(file)
        if (k.axes.isNotEmpty()) b.setFontVariationSettings(k.variationSettings())
        b.build() ?: return null
    }

    fun paintFor(f: FontSpec): Paint = paints.getOrPut(f) {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = typeface(f); textSize = f.size.toFloat()
            // a web font without a bold or italic face of its own: the platform's synthetic styles
            f.families.firstOrNull()?.let { fam -> WebFontKey.parse(fam)?.let { k -> isFakeBoldText = k.fakeBold; if (k.fakeItalic) textSkewX = -0.25f } }
        }
    }

    override val stats: MeasureStats get() = cache.stats
    override fun width(text: String, font: FontSpec): Double = cache.width(text, font)
    override fun ascent(font: FontSpec) = cache.metrics(font)[0]
    override fun descent(font: FontSpec) = cache.metrics(font)[1]
    override fun xHeight(font: FontSpec): Double = font.size * 0.52
    override fun trim() { cache.clear() }
}

class AndroidPlatform : Platform {
    override val measurer = AndroidMeasurer()
    /** Audio and video (see AndroidMedia.kt); set once the app has a context. */
    @Volatile override var media: app.palladium.engine.media.MediaPlatform? = null
    /**
     * No Java-heap headroom check: since API 26 (our minSdk) bitmap pixels live in native memory, not the Java heap. The old check
     * (Java headroom < 96 MB + 2x pixels) failed on script-heavy pages such as bbc.com/news and called System.gc() for every image,
     * so each image waited for a full collection and then was dropped. Size is bounded by downsampling instead.
     * A failure logs why, so the diagnostics log says whether the bytes or the decoder were at fault.
     */
    override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) } catch (e: Throwable) { log("image decode: bounds failed: $e"); return null }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) { log("image decode: format not recognised by BitmapFactory ($mime, ${bytes.size} bytes)"); return null }
        // downsample huge images to bound memory (at most 1280 px on the long side)
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / sample > 1280) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) } catch (e: Throwable) { log("image decode: ${opts.outWidth}x${opts.outHeight} sample $sample failed: $e"); return null }
        if (bmp == null) { log("image decode: ${opts.outWidth}x${opts.outHeight} sample $sample returned null ($mime)"); return null }
        return ImageInfo(opts.outWidth.toDouble(), opts.outHeight.toDouble(), bmp)
    }
    private val lines = java.util.ArrayDeque<String>()
    private val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
    override fun log(msg: String) {
        if (!BuildConfig.DEV_TOOLS) return   // release builds write no diagnostics at all: not to logcat, memory, the file or the self-test
        Log.d("Palladium", msg)
        val line = synchronized(lines) { (time.format(java.util.Date()) + " " + msg.take(4000)).also { if (lines.size >= 400) lines.removeFirst(); lines.addLast(it) } }
        diskLog?.add(line)
        logSink?.invoke(line)
    }
    /** The self-test's copy of every log line (with its time) while a run is going; any thread. */
    @Volatile var logSink: ((String) -> Unit)? = null
    /** Recent engine log lines, newest first, for the in-app diagnostics view; then the end of the previous session's file log. */
    fun recentLog(): String = synchronized(lines) { lines.descendingIterator().asSequence().joinToString("\n") } +
        (diskLog?.previous?.takeIf { it.isNotEmpty() }?.let { "\n\n---- previous session (newest first) ----\n" + it.asReversed().joinToString("\n") } ?: "")
    /** The log also goes to a file in the app's private storage, so the lines before a kill (an ANR) can be read at the next start. */
    @Volatile var diskLog: DiskLog? = null
}

/**
 * Appends log lines to `diagnostics.log` in [dir] (private app storage, no permission) on its own thread, flushed per line, so they
 * survive the process being killed. Past [MAX_BYTES] the file becomes `diagnostics.1.log` (one old file kept). At start the end of
 * the previous session's lines is read back into [previous].
 */
class DiskLog(private val dir: java.io.File) {
    private val queue = java.util.concurrent.LinkedBlockingQueue<String>(5000)
    @Volatile var previous: List<String> = emptyList(); private set
    fun add(line: String) { queue.offer(line) }   // full: dropped, never waits
    init {
        Thread({
            try {
                val f = java.io.File(dir, "diagnostics.log")
                previous = try { if (f.exists()) f.readLines().takeLast(400) else emptyList() } catch (e: Exception) { emptyList() }
                var out = java.io.FileOutputStream(f, true).bufferedWriter()
                var size = f.length()
                out.write("==== session started ${java.util.Date()} ====\n"); out.flush()
                while (true) {
                    val l = queue.take()
                    out.write(l); out.write("\n")
                    if (queue.isEmpty()) out.flush()
                    size += l.length + 1
                    if (size > MAX_BYTES) {
                        out.close()
                        f.renameTo(java.io.File(dir, "diagnostics.1.log"))
                        out = java.io.FileOutputStream(f, false).bufferedWriter(); size = 0
                    }
                }
            } catch (e: Throwable) { Log.w("Palladium", "disk log stopped", e) }
        }, "palladium-log").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY }.start()
    }
    companion object { const val MAX_BYTES = 512L * 1024 }
}

/**
 * Notices the UI thread not running a posted task for [STALL_MS] and logs its stack and the page threads' stacks (the next
 * "not responding" becomes a readable trace). One report per stall, a second one if it lasts past 3x [STALL_MS]; [MAX_REPORTS] per session.
 */
class MainThreadWatchdog(private val log: (String) -> Unit) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var lastPong = android.os.SystemClock.uptimeMillis()
    @Volatile private var pinged = false
    @Volatile private var paused = false
    private var reports = 0
    /** The activity left the screen: its time away is not a stall (the process may be frozen, the UI thread idle). */
    fun pause() { paused = true }
    /** Back on the screen: the clock starts again from now. */
    fun resume() { lastPong = android.os.SystemClock.uptimeMillis(); pinged = false; paused = false }
    fun start() {
        Thread({
            var reportedAt = 0L
            while (reports < MAX_REPORTS) {
                val slept0 = android.os.SystemClock.uptimeMillis()
                try { Thread.sleep(500) } catch (e: InterruptedException) { return@Thread }
                val now = android.os.SystemClock.uptimeMillis()
                // this thread slept far past its 500 ms: the whole process was frozen or throttled, not just the UI thread
                if (now - slept0 > STALL_MS / 2 * 3) { lastPong = now; pinged = false; reportedAt = 0; continue }
                if (paused) { reportedAt = 0; continue }
                if (!pinged) { pinged = true; main.post { pinged = false; lastPong = android.os.SystemClock.uptimeMillis() } }
                val stalled = android.os.SystemClock.uptimeMillis() - lastPong
                if (stalled < STALL_MS) { reportedAt = 0; continue }
                if (reportedAt != 0L && stalled < 3 * STALL_MS || reportedAt >= 3 * STALL_MS) continue
                reportedAt = stalled; reports++
                try { log(report(stalled)) } catch (e: Throwable) { return@Thread }   // out of memory while describing a stall: stop reporting, never crash
            }
        }, "palladium-watchdog").also { it.isDaemon = true }.start()
    }
    private fun report(ms: Long): String {
        val sb = StringBuilder("watchdog: UI thread has not responded for $ms ms\n")
        fun dump(t: Thread, st: Array<StackTraceElement>, max: Int) {
            sb.append("  thread ").append(t.name).append(" (").append(t.state).append(")\n")
            for (f in st.take(max)) sb.append("    at ").append(f).append('\n')
        }
        val mainThread = android.os.Looper.getMainLooper().thread
        dump(mainThread, mainThread.stackTrace, 30)
        for ((t, st) in Thread.getAllStackTraces()) if (t.name.startsWith("palladium-js") || t.name.startsWith("palladium-layout") || t.name.startsWith("palladium-loader")) dump(t, st, 14)
        return sb.toString()
    }
    companion object { const val STALL_MS = 2000L; const val MAX_REPORTS = 6 }
}
