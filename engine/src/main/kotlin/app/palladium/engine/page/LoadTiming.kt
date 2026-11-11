package app.palladium.engine.page

/** Where a page's load spent its time, for the `load:` diagnostics line. Written by the loading threads, read after the load. */
class LoadTiming {
    @Volatile var netMs = 0L
    @Volatile var parseMs = 0L
    /** Waiting for linked stylesheets (before scripts and again after them). */
    @Volatile var stylesMs = 0L
    /** The page's own scripts during the load, wall time, including what is broken out below. */
    @Volatile var scriptsMs = 0L
    @Volatile var forcedLayouts = 0
    @Volatile var forcedLayoutMs = 0L
    /** The script thread waiting for script downloads. */
    @Volatile var scriptFetchWaitMs = 0L
    /** Waiting for `<img>` downloads before the final layout, and for CSS background images after it. */
    @Volatile var imagesMs = 0L
    @Volatile var layoutMs = 0L
    /** The layout that showed the page before its scripts ran. */
    @Volatile var earlyLayoutMs = 0L
    /** Until the page was first shown (painted before its scripts finished), 0 if it was only shown at the end. */
    @Volatile var firstShownMs = 0L
    /** System.nanoTime() when the load started (0: not a tab load). */
    @Volatile var startNanos = 0L
    /** Until the host first painted a frame with text or an image of this page (first contentful paint), 0 if not yet. */
    @Volatile var firstContentMs = 0L

    fun line(totalMs: Long): String = "load: net $netMs ms, parse $parseMs ms, styles $stylesMs ms, scripts $scriptsMs ms " +
        "($forcedLayouts forced layouts $forcedLayoutMs ms, $scriptFetchWaitMs ms waiting for script downloads), images $imagesMs ms, layout $layoutMs ms" +
        (if (firstShownMs > 0) ", first shown at $firstShownMs ms (its layout $earlyLayoutMs ms)" else "") +
        (if (firstContentMs > 0) ", first content painted at $firstContentMs ms" else "") + ", total $totalMs ms"
}
