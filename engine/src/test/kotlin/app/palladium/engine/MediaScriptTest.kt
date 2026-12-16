package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.media.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/** `<video>`, `<audio>`, MediaSource and SourceBuffer from page scripts, over the fake media platform: members, events, promises, appends. */
@Timeout(60)
class MediaScriptTest {
    private val fake = FakeMediaPlatform()
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override val media: MediaPlatform get() = fake
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() } }

    private val files = mapOf("/a.mp4" to ByteArray(3000) { it.toByte() }, "/init.mp4" to MediaFixtures.mp4Init(MediaFixtures.bytes("frag-av.mp4")),
        "/seg0.m4s" to MediaFixtures.mp4Segments(MediaFixtures.bytes("frag-av.mp4"))[0], "/seg1.m4s" to MediaFixtures.mp4Segments(MediaFixtures.bytes("frag-av.mp4"))[1])
    private val ranges = java.util.Collections.synchronizedList(ArrayList<String>())

    private fun serve(): HttpClient = HttpClient().also { h ->
        h.replay = { req ->
            val path = req.url.substringAfter("example.test").substringBefore('?')
            val body = files[path]
            if (body == null) Response(req.url, 404, emptyMap(), ByteArray(0))
            else {
                val rng = req.headers["Range"]
                if (rng != null) {
                    ranges.add(rng)
                    val a = rng.removePrefix("bytes=").substringBefore('-').toInt(); val b = minOf(rng.substringAfter('-').toInt(), body.size - 1)
                    Response(req.url, 206, mapOf("content-type" to listOf("video/mp4"), "content-range" to listOf("bytes $a-$b/${body.size}")), body.copyOfRange(a, b + 1))
                } else Response(req.url, 200, mapOf("content-type" to listOf("video/mp4")), body)
            }
        }
    }

    /** Loads [script] at the end of a page; it reports through `log(x)`, which keeps `document.documentElement`'s data-log up to date. */
    private fun page(script: String, body: String = ""): Page {
        val src = "var __l = []; function log(s) { __l.push(String(s)); document.documentElement.setAttribute('data-log', __l.join(',')); }\ntry {\n$script\n} catch (e) { log('threw ' + e); }"
        val p = Page(platform, serve()).also { pages.add(it); it.javascriptEnabled = true }
        p.loadHtml("<!doctype html><html><head></head><body>$body<script>$src</script></body></html>", "https://example.test/index.html")
        return p
    }
    private fun log(p: Page) = p.doc.documentElement!!.getAttribute("data-log") ?: ""
    private fun until(what: String, ms: Long = 5000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out waiting for $what; logs ${logs.takeLast(8)}") }
    private fun waitLog(p: Page, needle: String) = until("'$needle' in the log") { needle in log(p) }

    @Test fun theMembersAnswerFromThePlatform() {
        val p = page("""
            var v = document.createElement('video'), a = new Audio();
            log(typeof v.play + ',' + v.paused + ',' + v.readyState + ',' + v.networkState + ',' + isNaN(v.duration) + ',' + v.buffered.length + ',' + v.error);
            log(v.canPlayType('video/mp4; codecs="avc1.64001f"'));
            log(v.canPlayType('video/x-flv') === '' );
            log(a.canPlayType('audio/mpeg'));
            log(MediaSource.isTypeSupported('video/mp4; codecs="avc1.64001f, mp4a.40.2"') + ' ' + MediaSource.isTypeSupported('video/mp4; codecs="hvc1"'));
            log((v instanceof HTMLVideoElement) + ' ' + (a instanceof HTMLAudioElement) + ' ' + (typeof MediaError) + ' ' + (typeof TimeRanges) + ' ' + (typeof SourceBuffer));
            v.volume = 0.5; v.muted = true; v.playbackRate = 1.5; log(v.volume + ' ' + v.muted + ' ' + v.playbackRate);
            try { v.volume = 2; } catch (e) { log(e.name); }
            var d = document.createElement('div'); log(typeof d.play + ' ' + typeof d.canPlayType);
        """)
        val l = log(p).split(',')
        assertEquals("function", l[0]); assertEquals("true", l[1]); assertEquals("0", l[2]); assertEquals("0", l[3]); assertEquals("true", l[4]); assertEquals("0", l[5]); assertEquals("null", l[6])
        assertEquals("probably", l[7]); assertEquals("true", l[8]); assertEquals("maybe", l[9]); assertEquals("true false", l[10])
        assertEquals("true true function function function", l[11]); assertEquals("0.5 true 1.5", l[12]); assertEquals("IndexSizeError", l[13]); assertEquals("undefined undefined", l[14])
    }

    @Test fun mediaCapabilitiesAnswersFromTheDecoders() {
        val p = page("""
            var mc = navigator.mediaCapabilities;
            log(Object.prototype.toString.call(mc) + ' ' + (typeof mc.decodingInfo));
            var v = function (ct, w, h, f) { return { type: 'media-source', video: { contentType: ct, width: w, height: h, bitrate: 1e6, framerate: f } }; };
            mc.decodingInfo(v('video/webm; codecs="vp09.00.10.08"', 1280, 720, 30)).then(function (r) { log('a ' + r.supported + r.smooth + r.powerEfficient); });
            mc.decodingInfo(v('video/webm; codecs="vp9"', 99999, 720, 30)).then(function (r) { log('b ' + r.supported); });
            mc.decodingInfo(v('video/webm; codecs="vp9"', 1280, 720, 9999)).then(function (r) { log('c ' + r.supported); });
            mc.decodingInfo(v('video/webm; codecs="vp09.02.51.10.01.09.99.99.00"', 1280, 720, 30)).then(function (r) { log('d ' + r.supported); });
            mc.decodingInfo({ type: 'file', video: { contentType: 'video/webm' } }).catch(function (e) { log('e ' + e.name); });
            mc.decodingInfo({ type: 'file' }).catch(function (e) { log('f ' + e.name); });
            mc.decodingInfo({ type: 'media-source', audio: { contentType: 'audio/webm; codecs="opus"' } }).then(function (r) { log('g ' + r.supported + r.powerEfficient); });
            mc.decodingInfo({ type: 'media-source', video: { contentType: 'audio/webm; codecs="opus"', width: 1, height: 1, bitrate: 1, framerate: 1 } }).catch(function (e) { log('h ' + e.name); });
        """)
        waitLog(p, "h TypeError")
        val l = log(p)
        for (x in listOf("[object MediaCapabilities] function", "a truefalse".replace("truefalse", "truetruetrue"), "b false", "c false", "d false", "e TypeError", "f TypeError", "g truefalse", "h TypeError")) assertTrue(x in l.split(','), "$x in $l")
    }

    @Test fun performanceObserverListsTheEntryTypesLikeChrome() {
        val p = page("""
            log(typeof PerformanceObserver.supportedEntryTypes + ' ' + PerformanceObserver.supportedEntryTypes.includes('event') + ' ' + Object.isFrozen(PerformanceObserver.supportedEntryTypes));
        """)
        assertEquals("object true true", log(p))
    }

    @Test fun eventsPromisesAndTimeRangesThroughAMutedPlay() {
        val p = page("""
            var v = document.createElement('video'); v.muted = true; document.body.appendChild(v);
            ['loadstart','durationchange','loadedmetadata','loadeddata','canplay','canplaythrough','play','playing','waiting','pause','ended','seeking','seeked','volumechange','ratechange','resize','timeupdate'].forEach(function (t) { v.addEventListener(t, function () { if (t !== 'timeupdate') log(t); }); });
            v.src = '/a.mp4';
            v.play().then(function () { log('resolved'); }, function (e) { log('rejected ' + e.name); });
            window.v = v;
        """)
        until("a player") { fake.players.size == 1 }
        val pl = fake.players[0]
        assertTrue(pl.source is PlayerSource.Progressive)
        pl.metadata(MediaInfo(8.0, 640, 360, hasVideo = true, hasAudio = true, videoCodec = "avc1", decoder = "fake"))
        pl.firstFrame(); pl.buffer(0.0, 8.0)
        waitLog(p, "resolved")
        assertEquals("volumechange,loadstart,play,waiting,durationchange,loadedmetadata,resize,loadeddata,canplay,playing,resolved,canplaythrough".split(',').toSet(), log(p).split(',').toSet())
        val order = log(p).split(',')
        assertTrue(order.indexOf("loadstart") < order.indexOf("play") && order.indexOf("loadedmetadata") < order.indexOf("loadeddata") && order.indexOf("canplay") < order.indexOf("playing"), log(p))
        assertTrue(pl.playing)
    }

    @Test fun unmutedPlayWithoutATapRejectsWithNotAllowedError() {
        val p = page("""
            var v = document.createElement('video'); v.src = '/a.mp4';
            v.play().then(function () { log('resolved'); }, function (e) { log('rejected ' + e.name + ' ' + (e instanceof DOMException)); });
        """)
        waitLog(p, "rejected")
        assertEquals("rejected NotAllowedError true", log(p))
    }

    @Test fun anUnplayableSourceFiresErrorWithAMediaError() {
        fake.containers.clear()
        val p = page("""
            var v = document.createElement('video'); v.muted = true;
            v.addEventListener('error', function () { log('error ' + v.error.code + ' ' + (v.error instanceof MediaError) + ' ' + v.networkState); });
            var s = document.createElement('source'); s.src = '/a.mp4'; s.type = 'video/mp4'; v.appendChild(s);
            v.src = '/missing.mp4';
        """)
        waitLog(p, "error ")
        assertEquals("error 4 true 3", log(p))
    }

    @Test fun currentTimeAndSeekThroughTheElement() {
        val p = page("""
            var v = document.createElement('video'); v.muted = true; v.src = '/a.mp4'; window.v = v;
            v.addEventListener('seeked', function () { log('seeked ' + v.currentTime); });
            v.addEventListener('loadedmetadata', function () { v.currentTime = 3; });
        """)
        until("a player") { fake.players.size == 1 }
        fake.players[0].metadata(MediaInfo(8.0, 10, 10, hasVideo = true)); fake.players[0].firstFrame()
        waitLog(p, "seeked")
        assertEquals("seeked 3", log(p)); assertEquals(3.0, fake.players[0].lastSeek)
    }

    @Test fun aPageServedAsTheMediaFailsFastAndIsNeverHandedToTheDecoder() {
        val p = Page(platform, HttpClient().also { h -> h.replay = { req -> Response(req.url, 200, mapOf("content-type" to listOf("text/html; charset=utf-8")), "<!doctype html><html></html>".toByteArray()) } }).also { pages.add(it); it.javascriptEnabled = true }
        p.loadHtml("<!doctype html><html><body><script>var v = document.createElement('video'); v.muted = true; v.addEventListener('error', function () { document.documentElement.setAttribute('data-log', 'error ' + v.error.code); }); v.src = '/news';</script></body></html>", "https://example.test/index.html")
        waitLog(p, "error 4")
        assertTrue(fake.players.isEmpty())
    }

    @Test fun progressiveBytesComeThroughTheClientAsRangeRequests() {
        val p = page("var v = document.createElement('video'); v.src = '/a.mp4'; v.muted = true;")
        until("a player") { fake.players.size == 1 }
        val src = (fake.players[0].source as PlayerSource.Progressive).bytes
        assertEquals(3000L, src.size)
        val b = ByteArray(10); assertEquals(10, src.read(100, b, 0, 10)); assertEquals(100.toByte(), b[0])
        assertEquals(-1, src.read(3000, b, 0, 10))
        assertTrue(ranges.first().startsWith("bytes=0-"), ranges.toString())
        assertEquals("video/mp4", fake.players[0].source.let { (it as PlayerSource.Progressive).mime })
    }

    @Test fun mediaSourceAppendsBufferedAndEndOfStream() {
        val p = page("""
            var ms = new MediaSource(), v = document.createElement('video'); v.muted = true; window.v = v;
            v.src = URL.createObjectURL(ms);
            log(ms.readyState + ' ' + v.src.indexOf('blob:'));
            ms.addEventListener('sourceopen', function () {
                log('open ' + ms.readyState);
                var sb = ms.addSourceBuffer('video/mp4; codecs="avc1.64001f, mp4a.40.2"');
                var n = 0, names = ['/init.mp4', '/seg0.m4s', '/seg1.m4s'];
                function next() {
                    if (n === names.length) { ms.duration = 2.1; ms.endOfStream(); log('ended ' + ms.readyState + ' ' + sb.buffered.length + ' ' + sb.buffered.start(0).toFixed(1) + ' ' + sb.buffered.end(0).toFixed(1) + ' ' + ms.duration); return; }
                    fetch(names[n++]).then(function (r) { return r.arrayBuffer(); }).then(function (b) { sb.appendBuffer(b); log('updating ' + sb.updating); });
                }
                sb.addEventListener('updateend', function () { log('updateend'); next(); });
                sb.addEventListener('updatestart', function () { log('updatestart'); });
                sb.addEventListener('update', function () { log('update'); });
                next();
            });
        """)
        waitLog(p, "ended ")
        val l = log(p)
        assertTrue(l.startsWith("closed 0,open open"), l)
        assertTrue("updating true,updatestart,update,updateend" in l, l)
        assertEquals(3, Regex("updateend").findAll(l).count())
        assertTrue("ended ended 1 0.0 2.0 2.1" in l, l)
        until("the element opened the stream") { fake.players.size == 1 }
        val stream = (fake.players[0].source as PlayerSource.Stream).source
        assertNotNull(stream.videoTrack()); assertNotNull(stream.audioTrack()); assertTrue(stream.ended); assertEquals(2.1, stream.durationSec)
    }

    @Test fun endOfStreamGivesAnUnknownDurationTheBufferedEnd() {
        val p = page("""
            var ms = new MediaSource(), v = document.createElement('video'); v.muted = true; window.v = v;
            v.src = URL.createObjectURL(ms);
            ms.addEventListener('sourceopen', function () {
                var sb = ms.addSourceBuffer('video/mp4; codecs="avc1.64001f, mp4a.40.2"');
                var n = 0, names = ['/init.mp4', '/seg0.m4s', '/seg1.m4s'];
                function next() {
                    if (n === names.length) { ms.duration = Infinity; ms.endOfStream(); log('ended ' + ms.duration + ' ' + sb.buffered.end(0).toFixed(1)); return; }
                    fetch(names[n++]).then(function (r) { return r.arrayBuffer(); }).then(function (b) { sb.appendBuffer(b); });
                }
                sb.addEventListener('updateend', next);
                next();
            });
        """)
        waitLog(p, "ended ")
        assertTrue(Regex("ended 2\\.0\\d+ 2\\.0").containsMatchIn(log(p)), log(p))   // finite, the last sample end
    }

    @Test fun sourceBufferRulesThrowTheStandardsErrors() {
        val p = page("""
            var ms = new MediaSource();
            try { ms.addSourceBuffer('video/mp4; codecs="avc1.64001f"'); } catch (e) { log(e.name); }
            var v = document.createElement('video'); v.src = URL.createObjectURL(ms);
            ms.addEventListener('sourceopen', function () {
                try { ms.addSourceBuffer('video/x-flv'); } catch (e) { log(e.name); }
                var sb = ms.addSourceBuffer('video/mp4; codecs="avc1.64001f"');
                sb.appendBuffer(new ArrayBuffer(0));
                try { sb.appendBuffer(new ArrayBuffer(0)); } catch (e) { log(e.name); }
                try { sb.timestampOffset = 1; } catch (e) { log(e.name); }
                sb.addEventListener('updateend', function () {
                    ms.removeSourceBuffer(sb);
                    try { sb.appendBuffer(new ArrayBuffer(1)); } catch (e) { log(e.name); }
                    log('len ' + ms.sourceBuffers.length);
                });
            });
        """)
        waitLog(p, "len ")
        assertEquals("InvalidStateError,NotSupportedError,InvalidStateError,InvalidStateError,InvalidStateError,len 0", log(p))
    }

    @Test fun badSegmentFiresErrorAndLeavesTheSourceEnded() {
        val p = page("""
            var ms = new MediaSource(), v = document.createElement('video'); v.src = URL.createObjectURL(ms);
            ms.addEventListener('sourceopen', function () {
                var sb = ms.addSourceBuffer('video/mp4; codecs="avc1.64001f"');
                sb.addEventListener('error', function () { log('error'); });
                sb.addEventListener('updateend', function () { log('updateend ' + sb.updating); setTimeout(function () { log(ms.readyState); }, 50); });
                sb.appendBuffer(new Uint8Array(64));
            });
        """)
        waitLog(p, "ended")
        assertEquals("error,updateend false,ended", log(p))
    }

    @Test fun encryptedMediaIsRefusedCleanly() {
        val p = page("""
            navigator.requestMediaKeySystemAccess('com.widevine.alpha', [{ initDataTypes: ['cenc'] }]).then(function () { log('granted'); }, function (e) { log(e.name); });
        """)
        waitLog(p, "NotSupportedError")
    }

    @Test fun leavingThePageReleasesEveryPlayer() {
        val p = page("var v = document.createElement('video'); v.muted = true; v.src = '/a.mp4'; var a = new Audio('/a.mp4'); a.muted = true;")
        until("two players") { fake.players.size == 2 }
        p.shutdown()
        until("both released") { fake.players.all { it.released } }
        assertTrue(logs.count { it.startsWith("media: ") && "release (page closed)" in it } == 2, logs.toString())
    }

    @Test fun noMoreThanAFewPlayersAreKeptOnAPage() {
        val p = page("for (var i = 0; i < 6; i++) { var v = document.createElement('video'); v.muted = true; v.src = '/a.mp4?' + i; window['v' + i] = v; }")
        until("six players made") { fake.players.size == 6 }
        until("two given back") { fake.players.count { it.released } >= 2 }
        assertTrue(fake.players.count { !it.released } <= MediaManager.MAX_PLAYERS)
    }
}
