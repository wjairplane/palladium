package app.palladium.engine.media

import app.palladium.engine.dom.Element

/** Where the native controls of a `<video controls>` / `<audio controls>` sit inside the content box, and what a tap on each does. */
object MediaControls {
    const val BAR_H = 40.0
    enum class Kind { SURFACE, PLAY, SEEK, MUTE }

    class Rect(val x: Double, val y: Double, val w: Double, val h: Double) { fun contains(px: Double, py: Double) = px >= x && px < x + w && py >= y && py < y + h }
    class Layout(val bar: Rect, val play: Rect, val time: Rect?, val seek: Rect, val mute: Rect?)

    /** The bar of a video is the bottom [BAR_H] px of its box; an audio element is all bar. */
    fun layout(w: Double, h: Double, audio: Boolean, hoursLong: Boolean = false): Layout {
        val barH = if (audio) h else minOf(BAR_H, h)
        val by = h - barH
        val ic = 24.0; val cy = by + (barH - ic) / 2
        val play = Rect(8.0, cy, ic, ic)
        var x = play.x + ic + 8
        val showTime = w >= 220
        val timeW = if (hoursLong) 104.0 else 84.0
        val time = if (showTime) Rect(x, cy, timeW, ic) else null
        if (time != null) x += timeW + 4
        val showMute = w >= 150
        val mute = if (showMute) Rect(w - 8 - ic, cy, ic, ic) else null
        val seekEnd = (mute?.x ?: w) - 8
        val seek = Rect(x, cy, maxOf(0.0, seekEnd - x), ic)
        return Layout(Rect(0.0, by, w, barH), play, time, seek, mute)
    }

    /** Keep the center button clear of the seek thumb even when the control row reaches the picture center. */
    fun videoPlayOverlay(w: Double, h: Double): Rect {
        val aboveThumb = (h - minOf(BAR_H, h) / 2 - 6.0).coerceAtLeast(0.0)
        val radius = minOf(28.0, w / 2, aboveThumb / 2)
        val centerY = minOf(h / 2, aboveThumb - radius)
        return Rect(w / 2 - radius, centerY - radius, radius * 2, radius * 2)
    }

    fun format(sec: Double): String {
        if (sec.isNaN() || sec < 0) return "0:00"
        if (sec.isInfinite()) return "live"
        val t = sec.toLong(); val h = t / 3600; val m = (t / 60) % 60; val s = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}

/** What the hit test reports for a point on a control: the element, which control, and for the seek bar how far along it the point is (0..1). */
class MediaHit(val element: Element, val kind: MediaControls.Kind, val fraction: Double = 0.0, val at: Long = System.currentTimeMillis())

/** A hit area the painter announces for one control of [element]; the hit test turns the one on top into a [MediaHit]. */
class MediaControlTarget(val element: Element, val kind: MediaControls.Kind, val seekX: Double = 0.0, val seekW: Double = 1.0)
