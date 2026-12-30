package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.*
import app.palladium.engine.media.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import app.palladium.engine.selftest.TapTarget
import app.palladium.engine.selftest.findMediaPlayTarget
import java.lang.ref.WeakReference
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/** What the painter draws for `<video>` and `<audio>`: frames, poster, controls; and what a tap on a control hits. */
@Timeout(60)
class MediaPaintTest {
    private val fake = FakeMediaPlatform()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 6.0
            override fun ascent(font: FontSpec) = 10.0
            override fun descent(font: FontSpec) = 3.0
        }
        override val media: MediaPlatform get() = fake
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() } }

    private class Rec : Gfx by HitGfx(-1.0, -1.0) {
        val images = ArrayList<Pair<Any, DoubleArray>>()
        val text = ArrayList<String>()
        val rects = ArrayList<DoubleArray>()
        var tx = 0.0; var ty = 0.0
        private val st = ArrayList<DoubleArray>()
        override fun save() { st.add(doubleArrayOf(tx, ty)) }
        override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) = save()
        override fun restore() { if (st.isNotEmpty()) st.removeAt(st.size - 1).let { tx = it[0]; ty = it[1] } }
        override fun translate(dx: Double, dy: Double) { tx += dx; ty += dy }
        override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { this.text.add(text) }
        override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) { images.add(image to doubleArrayOf(tx + dx, ty + dy, dw, dh)) }
        override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) { rects.add(doubleArrayOf(tx + x, ty + y, w, h, color.toDouble())) }
        override fun imageSize(image: Any): Pair<Double, Double>? = (image as? String)?.let { 320.0 to 180.0 }
    }

    private fun open(body: String): Page {
        val h = HttpClient(); h.replay = { req -> Response(req.url, 200, mapOf("content-type" to listOf("video/mp4")), ByteArray(2000)) }
        val p = Page(platform, h).also { pages.add(it); it.javascriptEnabled = true; it.deviceWidth = 400.0; it.deviceHeight = 600.0 }
        p.loadHtml("<!doctype html><html><head><style>body{margin:0}</style></head><body>$body</body></html>", "https://example.test/")
        p.ensureLayout()
        return p
    }
    private fun paint(p: Page): Rec { val g = Rec(); p.paintTree(p.ensureLayout(), g, PaintOptions(0.0, 0.0, 400.0, 600.0)); return g }
    private fun until(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 5000; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out: $what") }

    @Test fun aPlayingVideoDrawsItsFrameInTheContentBoxAndNothingElseOverIt() {
        val p = open("<video id=v src='/a.mp4' width=320 height=180></video>")
        paint(p)   // the first paint makes the element's state and starts it
        until("a player") { fake.players.size == 1 }
        val pl = fake.players[0]
        pl.metadata(MediaInfo(10.0, 320, 180, hasVideo = true)); pl.firstFrame()
        val g = paint(p)
        assertEquals(1, g.images.size, "the frame is drawn once")
        val (h, r) = g.images[0]; assertEquals("frame", h)
        assertEquals(0.0, r[0]); assertEquals(0.0, r[1]); assertEquals(320.0, r[2]); assertEquals(180.0, r[3])
        assertTrue(g.text.isEmpty(), "no controls without the controls attribute: ${g.text}")
    }

    @Test fun aVideoWithoutAttributesTakesItsPictureSizeOnceKnownAndLaysOutAgain() {
        val p = open("<video id=v src='/a.mp4' style='width:200px'></video>")
        val v = p.doc.getElementById("v")!!
        paint(p); until("a player") { fake.players.size == 1 }
        assertEquals(100.0, (p.ensureLayout().boxes[v] as ReplacedBox).h, 0.5)   // 300 x 150 until the player knows
        fake.players[0].metadata(MediaInfo(10.0, 320, 180, hasVideo = true))
        until("laid out again") { (p.ensureLayout().boxes[v] as ReplacedBox).h > 110.0 }
        assertEquals(112.5, (p.ensureLayout().boxes[v] as ReplacedBox).h, 0.5)
    }

    @Test fun aWideVideoIsFittedInsideItsBoxWithObjectFitContain() {
        val p = open("<video src='/a.mp4' width=320 height=320></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        fake.players[0].metadata(MediaInfo(10.0, 320, 180, hasVideo = true)); fake.players[0].firstFrame()
        val r = paint(p).images.single().second
        assertEquals(320.0, r[2]); assertEquals(180.0, r[3]); assertEquals(70.0, r[1])   // centred vertically in the 320 px box
    }

    @Test fun controlsShowThePlayIconTheTimeAndTheSeekBar() {
        val p = open("<video id=v controls src='/a.mp4' width=320 height=180></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        fake.players[0].metadata(MediaInfo(125.0, 320, 180, hasVideo = true)); fake.players[0].firstFrame()
        val g = paint(p)
        assertTrue("0:00 / 2:05" in g.text, g.text.toString())
    }

    @Test fun tapsOnControlsAreHitTestedAsControlsOfTheVideoElement() {
        val p = open("<video id=v controls src='/a.mp4' width=320 height=180></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        fake.players[0].metadata(MediaInfo(4000.0, 320, 180, hasVideo = true)); fake.players[0].firstFrame()
        val tree = p.ensureLayout(); val v = p.doc.getElementById("v")!!
        val opts = PaintOptions(0.0, 0.0, 400.0, 600.0)
        fun hit(x: Double, y: Double): Pair<Node?, MediaHit?> { p.lastControlHit = null; val n = p.hitTestTree(tree, x, y, opts); return n to p.lastControlHit }
        val l = MediaControls.layout(320.0, 180.0, false, hoursLong = true)
        fun kindAt(rc: MediaControls.Rect, fx: Double = 0.5): Pair<MediaControls.Kind?, Double?> { val (n, m) = hit(rc.x + rc.w * fx, rc.y + rc.h / 2); assertSame(v, n); return m?.kind to m?.fraction }
        assertEquals(MediaControls.Kind.PLAY, kindAt(l.play).first)
        assertEquals(MediaControls.Kind.MUTE, kindAt(l.mute!!).first)
        val (k, f) = kindAt(l.seek, 0.25); assertEquals(MediaControls.Kind.SEEK, k); assertEquals(0.25, f!!, 0.02)
        assertEquals(MediaControls.Kind.SURFACE, hit(160.0, 60.0).second?.kind)
        // outside the video nothing is a control
        assertNull(hit(380.0, 300.0).second)
    }

    @Test fun aCompactPausedVideoPlaysAtThePictureCenterAndSeeksOnTheTrack() {
        val http = HttpClient().apply {
            replay = { req -> Response(req.url, 200, mapOf("content-type" to listOf("video/mp4")), ByteArray(2000)) }
        }
        val tab = Tab(platform, http)
        try {
            val p = tab.page
            p.loadHtml("<!doctype html><style>body{margin:0}video{display:block}</style><video id=v controls src='/a.mp4' width=120 height=60></video>", "https://example.test/")
            paint(p)
            until("a player") { fake.players.size == 1 }
            val player = fake.players.single()
            player.metadata(MediaInfo(100.0, 320, 180, hasVideo = true))
            player.firstFrame()
            val v = p.doc.getElementById("v")!!
            val st = p.media()!!.stateFor(v)!!
            until("a paused first frame") { st.duration == 100.0 && st.frame() != null }
            val tree = p.ensureLayout()
            val opts = PaintOptions(0.0, 0.0, 400.0, 600.0)
            fun hit(x: Double, y: Double): Node? {
                p.lastControlHit = null
                return p.hitTestTree(tree, x, y, opts)
            }

            val center = hit(60.0, 30.0)
            assertSame(v, center)
            assertEquals(MediaControls.Kind.PLAY, p.lastControlHit?.kind)
            tab.click(center)
            until("playback started") { player.playing }
            assertTrue(player.lastSeek.isNaN())
            hit(60.0, 30.0)
            assertEquals(MediaControls.Kind.SEEK, p.lastControlHit?.kind, "the overlay disappears during playback")

            val play = MediaControls.layout(120.0, 60.0, false).play
            val pause = hit(play.x + play.w / 2, play.y + play.h / 2)
            assertEquals(MediaControls.Kind.PLAY, p.lastControlHit?.kind)
            tab.click(pause)
            until("playback paused") { !player.playing }

            val track = MediaControls.layout(120.0, 60.0, false).seek
            val seek = hit(track.x + track.w / 2, track.y + track.h / 2)
            assertEquals(MediaControls.Kind.SEEK, p.lastControlHit?.kind)
            tab.click(seek)
            until("paused seek reached 50 s") { player.lastSeek == 50.0 }
            assertFalse(player.playing)
        } finally {
            tab.close()
        }
    }

    @Test fun selfTestTargetsVisiblePlayControlsAcrossMediaSizes() {
        val p = open("""
            <video id=compact controls preload=none src='/a.mp4' style='display:block;width:120px;height:60px;border:2px solid;padding:8px'></video>
            <video id=wide controls preload=none src='/a.mp4' style='display:block;width:320px;height:180px'></video>
            <audio id=audio controls preload=none src='/a.mp3'></audio>
        """.trimIndent())
        paint(p)
        val tree = p.ensureLayout()
        val options = PaintOptions(0.0, 0.0, 400.0, 600.0)
        fun target(id: String, hitOptions: PaintOptions = options): TapTarget? {
            val el = p.doc.getElementById(id)!!
            val box = tree.boxes[el] as ReplacedBox
            val (x, y) = tree.layout.docPos(box)
            return findMediaPlayTarget(box, x - hitOptions.scrollX, y - hitOptions.scrollY, hitOptions) { px, py ->
                p.lastControlHit = null
                if (p.hitTestTree(tree, px, py, hitOptions) === el) p.lastControlHit else null
            }
        }
        assertEquals(70.0, assertNotNull(target("compact")).x)
        assertEquals(160.0, assertNotNull(target("wide")).x)
        assertEquals(20.0, assertNotNull(target("audio")).x)
        val belowOverlay = PaintOptions(scrollY = 46.0, viewportW = 400.0, viewportH = 600.0)
        assertEquals(30.0, assertNotNull(target("compact", belowOverlay)).x, "fall back to bar Play")
        val onlySeekVisible = PaintOptions(scrollX = 45.0, scrollY = 46.0, viewportW = 400.0, viewportH = 600.0)
        assertNull(target("compact", onlySeekVisible), "don't mistake a seek hit for Play")
    }

    @Test fun aControlHitDoesNotRetainTheReleasedPage() {
        val old = hitControlAndReleasePage()
        for (attempt in 1..40) {
            System.gc()
            if (old.get() == null) break
            Thread.sleep(25)
        }
        assertNull(old.get(), "the last media hit retained its document")
    }

    private fun hitControlAndReleasePage(): WeakReference<Page> {
        val page = open("<video id=v controls preload=none width=320 height=180></video>")
        try {
            val play = MediaControls.layout(320.0, 180.0, false).play
            val opts = PaintOptions(0.0, 0.0, 400.0, 600.0)
            val node = page.hitTestTree(page.ensureLayout(), play.x + play.w / 2, play.y + play.h / 2, opts)
            assertSame(page.doc.getElementById("v"), node)
            assertEquals(MediaControls.Kind.PLAY, page.lastControlHit?.kind)
            return WeakReference(page)
        } finally {
            pages.remove(page)
            page.release()
        }
    }

    @Test fun aVideoWithoutControlsAddsNoControlHits() {
        val p = open("<video id=v src='/a.mp4' width=320 height=180></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        val tree = p.ensureLayout(); p.lastControlHit = null
        assertSame(p.doc.getElementById("v"), p.hitTestTree(tree, 100.0, 170.0, PaintOptions(0.0, 0.0, 400.0, 600.0)))
        assertNull(p.lastControlHit)
    }

    @Test fun anAudioElementWithControlsIsABarThatPlays() {
        val p = open("<audio id=a controls src='/a.mp3'></audio>")
        val g0 = paint(p); until("a player") { fake.players.size == 1 }
        fake.players[0].metadata(MediaInfo(7.0, 0, 0, hasAudio = true, audioCodec = "mp3")); fake.players[0].firstFrame()
        val g = paint(p)
        assertTrue("0:00 / 0:07" in g.text, g.text.toString())
        assertTrue(g.images.isEmpty())
        val tree = p.ensureLayout(); val a = p.doc.getElementById("a")!!
        p.lastControlHit = null
        assertSame(a, p.hitTestTree(tree, 20.0, 27.0, PaintOptions(0.0, 0.0, 400.0, 600.0)))
        assertEquals(MediaControls.Kind.PLAY, p.lastControlHit?.kind)
    }

    @Test fun anAudioElementWithoutControlsIsNotShown() {
        val p = open("<p>x</p><audio id=a src='/a.mp3'></audio>")
        val t = p.ensureLayout()
        assertNull(t.boxes[p.doc.getElementById("a")!!])
    }

    @Test fun aVideoThatCannotPlayShowsAMessageAndTheElementsAreStillThereWithoutAPlatform() {
        val p = open("<video id=v controls src='/a.mp4' width=320 height=180></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        fake.players[0].fail(MediaErr.SRC_NOT_SUPPORTED, "no decoder on this device")
        until("the error") { p.mediaIfAny()?.stateFor(p.doc.getElementById("v")!!, false)?.errorCode == 4 }
        assertTrue(paint(p).text.any { "can't be played" in it })
    }

    @Test fun ATapOnTheSurfaceTogglesPlaybackThroughTheState() {
        val p = open("<video id=v controls src='/a.mp4' width=320 height=180></video>")
        paint(p); until("a player") { fake.players.size == 1 }
        val pl = fake.players[0]; pl.metadata(MediaInfo(100.0, 320, 180, hasVideo = true, hasAudio = true)); pl.firstFrame(); pl.buffer(0.0, 50.0)
        p.markActivated()
        val st = p.media()!!.stateFor(p.doc.getElementById("v")!!)!!
        st.togglePlay(); until("playing") { pl.playing }
        assertFalse(st.paused)
        st.togglePlay(); until("paused") { !pl.playing }
        assertTrue(st.paused)
    }
}
