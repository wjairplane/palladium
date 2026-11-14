package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/** `<video>`, `<audio>` and `new Audio()` as a browser that cannot play anything has them: the whole surface, no playback. */
@Timeout(60)
class MediaElementsTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() } }
    private fun run(script: String, body: String = ""): String {
        val p = Page(platform, HttpClient()).also { pages.add(it); it.javascriptEnabled = true }
        p.loadHtml("<head><title></title></head><body>$body<script>try { $script } catch (e) { document.title = 'threw ' + e }</script></body>", "http://127.0.0.1:9/index.html")
        val end = System.currentTimeMillis() + 3000
        while (p.doc.getElementsByTagName("title").first().textContent.let { it.isEmpty() } && System.currentTimeMillis() < end) Thread.sleep(10)
        return p.doc.getElementsByTagName("title").first().textContent
    }

    @Test fun theSurfaceOfAMediaElementThatCannotPlay() {
        val r = run("""
            var v = document.createElement('video'), a = new Audio(), r = [];
            r.push(typeof v.play, typeof v.pause, typeof v.load, v.canPlayType('video/mp4') === '', v.paused, v.ended, isNaN(v.duration), v.readyState, v.networkState, v.currentTime, v.volume, v.muted, v.autoplay, v.loop, v.controls, v.src === '', v.currentSrc === '', v.error === null);
            r.push(v instanceof HTMLVideoElement, v instanceof HTMLMediaElement, a instanceof HTMLAudioElement, a instanceof HTMLMediaElement, a.localName, a.preload);
            v.muted = true; v.volume = 0.5; v.currentTime = 12; v.loop = true; v.setAttribute('autoplay', '');
            r.push(v.muted, v.volume, v.currentTime, v.loop, v.hasAttribute('loop'), v.autoplay);
            v.src = '/clip.mp4'; r.push(v.networkState, v.error.code, v.src.indexOf('/clip.mp4') > 0);
            var d = document.createElement('div'); r.push(typeof d.play, typeof d.canPlayType, typeof d.paused, 'play' in d);
            var b = new Audio('/x.mp3'); r.push(b.getAttribute('src'));
            v.play().then(function () { r.push('resolved'); }, function (e) { r.push(e instanceof DOMException ? e.name : 'other'); document.title = r.join(); });
        """)
        assertEquals("function,function,function,true,true,false,true,0,0,0,1,false,false,false,false,true,true,true," +
            "true,true,true,true,audio,auto,true,0.5,12,true,true,true,3,4,true,undefined,undefined,undefined,true,/x.mp3,NotSupportedError", r.replace("'", ""))
    }

    @Test fun anImgKeepsItsOwnCurrentSrcAndSizeNextToTheMediaMembers() {
        val r = run("var i = document.createElement('img'); i.src = '/a.png'; var v = document.createElement('video'); v.width = 320;" +
            "document.title = [i.currentSrc.indexOf('/a.png') > 0, typeof i.play, v.width, v.getAttribute('width'), typeof i.width].join();")
        assertEquals("true,undefined,320,320,number", r)
    }
}
