package app.palladium.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.Log
import android.util.LruCache
import app.palladium.engine.layout.FontSpec
import app.palladium.engine.layout.ImageInfo
import app.palladium.engine.layout.TextMeasurer
import app.palladium.engine.page.Platform
import java.util.concurrent.ConcurrentHashMap

class AndroidMeasurer : TextMeasurer {
    private val paints = ConcurrentHashMap<FontSpec, Paint>()
    private val widths = object : LruCache<String, Float>(20000) {}

    fun typeface(f: FontSpec): Typeface {
        var base = Typeface.SANS_SERIF
        for (n in f.families) {
            val l = n.lowercase()
            val t: Typeface? = when (l) {
                "serif", "times", "times new roman", "georgia", "cambria" -> Typeface.SERIF
                "sans-serif", "system-ui", "-apple-system", "blinkmacsystemfont", "arial", "helvetica", "helvetica neue", "roboto", "segoe ui", "ui-sans-serif", "verdana", "tahoma", "noto sans" -> Typeface.SANS_SERIF
                "monospace", "courier", "courier new", "ui-monospace", "menlo", "consolas", "monaco", "sfmono-regular", "roboto mono" -> Typeface.MONOSPACE
                "cursive" -> Typeface.create("cursive", Typeface.NORMAL)
                else -> null
            }
            if (t != null) { base = t; break }
        }
        return if (Build.VERSION.SDK_INT >= 28) Typeface.create(base, f.weight.coerceIn(1, 1000), f.italic)
        else Typeface.create(base, (if (f.weight >= 600) Typeface.BOLD else 0) or (if (f.italic) Typeface.ITALIC else 0))
    }

    fun paintFor(f: FontSpec): Paint = paints.getOrPut(f) {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = typeface(f); textSize = f.size.toFloat() }
    }

    override fun width(text: String, font: FontSpec): Double {
        if (text.length > 40) return paintFor(font).measureText(text).toDouble()
        val key = "${font.hashCode()}|$text"
        widths.get(key)?.let { return it.toDouble() }
        val w = paintFor(font).measureText(text)
        widths.put(key, w)
        return w.toDouble()
    }
    override fun ascent(font: FontSpec) = -paintFor(font).fontMetrics.ascent.toDouble()
    override fun descent(font: FontSpec) = paintFor(font).fontMetrics.descent.toDouble()
    override fun xHeight(font: FontSpec): Double = font.size * 0.52
}

class AndroidPlatform : Platform {
    override val measurer = AndroidMeasurer()
    private companion object { const val MIN_HEADROOM = 96L * 1024 * 1024 }
    override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return null
            // downsample huge images to bound memory (max 2048px on the long side)
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / sample > 1280) sample *= 2
            val cost = (opts.outWidth / sample).toLong() * (opts.outHeight / sample) * 4
            // image-heavy pages must not exhaust the heap: skip the decode when it would leave too little headroom
            val rt = Runtime.getRuntime()
            if (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) < cost * 2 + MIN_HEADROOM) { System.gc(); if (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) < cost * 2 + MIN_HEADROOM) { Log.w("Palladium", "image skipped: low memory"); return null } }
            val o2 = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) } catch (e: Throwable) { null }
            if (bmp == null) return null
            ImageInfo(opts.outWidth.toDouble(), opts.outHeight.toDouble(), bmp)
        } catch (e: Throwable) { null }
    }
    private val lines = java.util.ArrayDeque<String>()
    private val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
    override fun log(msg: String) {
        Log.d("Palladium", msg)
        val line = synchronized(lines) { (time.format(java.util.Date()) + " " + msg.take(4000)).also { if (lines.size >= 400) lines.removeFirst(); lines.addLast(it) } }
        diskLog?.add(line)
    }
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
    private var reports = 0
    fun start() {
        Thread({
            var reportedAt = 0L
            while (reports < MAX_REPORTS) {
                try { Thread.sleep(500) } catch (e: InterruptedException) { return@Thread }
                if (!pinged) { pinged = true; main.post { pinged = false; lastPong = android.os.SystemClock.uptimeMillis() } }
                val stalled = android.os.SystemClock.uptimeMillis() - lastPong
                if (stalled < STALL_MS) { reportedAt = 0; continue }
                if (reportedAt != 0L && stalled < 3 * STALL_MS || reportedAt >= 3 * STALL_MS) continue
                reportedAt = stalled; reports++
                log(report(stalled))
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
