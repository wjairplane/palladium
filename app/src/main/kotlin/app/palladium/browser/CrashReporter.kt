package app.palladium.browser

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * Records why the app last died so the next launch can show it (there is no adb on the phone).
 * Java crashes are written by an uncaught-exception handler; native crashes, out-of-memory kills and
 * ANRs leave no Java trace, so they are read back from ApplicationExitInfo on Android 11+.
 */
object CrashReporter {
    private fun file(c: Context) = File(c.filesDir, "last-crash.txt")

    fun install(c: Context) {
        val app = c.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // out of memory on a worker thread (not the UI thread) is not a crash: the engine stops the pages' scripts and the app goes on
            if (t !== android.os.Looper.getMainLooper().thread && app.palladium.engine.page.Memory.isOom(e)) {
                android.util.Log.w("Palladium", "out of memory on thread '${t.name}', contained", e)
                app.palladium.engine.page.Memory.containOutOfMemory("thread ${t.name}")
                return@setDefaultUncaughtExceptionHandler
            }
            try {
                val rt = Runtime.getRuntime()
                file(app).writeText(buildString {
                    append("Java crash on thread '${t.name}'\n")
                    append("heap used ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB of max ${rt.maxMemory() shr 20} MB\n\n")
                    append(android.util.Log.getStackTraceString(e).take(6000))
                })
            } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    /** Text describing the previous abnormal exit, or null. Consumes it. */
    fun takePending(c: Context): String? {
        val f = file(c)
        if (f.exists()) { val s = f.readText(); f.delete(); markSeen(c); return s }
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = c.getSharedPreferences("crash", Context.MODE_PRIVATE)
            val seen = prefs.getLong("seen", 0L)
            val info = am.getHistoricalProcessExitReasons(c.packageName, 0, 5).firstOrNull { it.timestamp > seen && it.reason in bad } ?: return null
            prefs.edit().putLong("seen", info.timestamp).apply()
            val sb = StringBuilder("Last exit: ${reasonName(info.reason)} (status ${info.status})\n")
            info.description?.let { sb.append("description: $it\n") }
            sb.append("memory at exit: rss ${info.rss shr 10} MB, pss ${info.pss shr 10} MB\n")
            if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                try { info.traceInputStream?.use { sb.append("\nnative trace (strings):\n").append(printable(it.readBytes())) } } catch (_: Throwable) {}
            }
            sb.toString()
        } catch (_: Throwable) { null }
    }

    private val bad = setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)

    private fun markSeen(c: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getHistoricalProcessExitReasons(c.packageName, 0, 1).firstOrNull()?.let { c.getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putLong("seen", it.timestamp).apply() }
        } catch (_: Throwable) {}
    }

    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "Java crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding (ANR)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "killed for low memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization failure"
        else -> "reason $r"
    }

    /** Printable ASCII runs from a binary tombstone: signal names, abort message, library and function names. */
    private fun printable(b: ByteArray): String {
        val out = ArrayList<String>(); val cur = StringBuilder()
        for (x in b) { val ch = x.toInt() and 0xff; if (ch in 32..126) cur.append(ch.toChar()) else { if (cur.length >= 6) out.add(cur.toString()); cur.setLength(0) } }
        if (cur.length >= 6) out.add(cur.toString())
        return out.take(60).joinToString("\n").take(3500)
    }

    fun showIfPending(a: Activity) {
        val text = takePending(a) ?: return
        show(a, "Palladium closed unexpectedly", text)
    }

    fun show(a: Activity, title: String, text: String) {
        val tv = TextView(a).apply { this.text = text; textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true); val p = (16 * a.resources.displayMetrics.density).toInt(); setPadding(p, p, p, p) }
        AlertDialog.Builder(a).setTitle(title).setView(ScrollView(a).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ -> (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("crash", text)) }
            .setNeutralButton("Share") { _, _ -> a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share")) }
            .setNegativeButton("Close", null).show()
    }
}
