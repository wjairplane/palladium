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
    override fun log(msg: String) {
        Log.d("Palladium", msg)
        synchronized(lines) { if (lines.size >= 300) lines.removeFirst(); lines.addLast(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + msg.take(300)) }
    }
    /** Recent engine log lines, newest first, for the in-app diagnostics view. */
    fun recentLog(): String = synchronized(lines) { lines.descendingIterator().asSequence().joinToString("\n") }
}
