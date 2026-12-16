package app.palladium.engine.js.dom

import app.palladium.engine.dom.Element
import app.palladium.engine.js.*
import app.palladium.engine.media.*

/**
 * The script side of audio and video (see NOTES-media.md): `__media` natives over the page's [MediaManager], and media-prelude.js, which builds
 * HTMLMediaElement's members, TimeRanges, MediaError, MediaSource and SourceBuffer on them. Installed only where the platform can play media;
 * elsewhere the stub in net-prelude.js (a browser that decodes nothing) stays.
 */
object MediaApis {
    fun install(r: Realm, mgr: MediaManager) = with(r) {
        fun str(v: Any?) = JS.toStringSafe(v)
        fun elOf(v: Any?): Element = (v as? NodeObj)?.node as? Element ?: throw typeError("Illegal invocation")
        fun st(v: Any?): MediaElementState = mgr.stateFor(elOf(v)) ?: throw typeError("Illegal invocation")
        fun ranges(l: List<DoubleArray>): Any = newArray(l.flatMap { listOf<Any?>(it[0], it[1]) })
        fun num(v: Any?) = JS.toNumber(v)
        val n = JSObject(objectProto)

        method(n, "get", 2) { _, a, _ ->
            val s = st(a.arg(0))
            when (str(a.arg(1))) {
                "networkState" -> s.networkState.toDouble()
                "readyState" -> s.readyState.toDouble()
                "paused" -> s.paused
                "seeking" -> s.seeking
                "ended" -> s.ended
                "duration" -> s.duration
                "currentTime" -> s.currentTime
                "currentSrc" -> s.currentSrc
                "volume" -> s.volume
                "muted" -> s.muted
                "playbackRate" -> s.playbackRate
                "defaultPlaybackRate" -> s.defaultPlaybackRate
                "videoWidth" -> s.videoWidth.toDouble()
                "videoHeight" -> s.videoHeight.toDouble()
                "error" -> if (s.errorCode == 0) JSNull else newArray(listOf<Any?>(s.errorCode.toDouble(), s.errorMessage))
                "quality" -> s.stats.let { q -> newArray(listOf<Any?>((q?.decoded ?: 0).toDouble() + (q?.dropped ?: 0), (q?.dropped ?: 0).toDouble())) }
                else -> Undefined
            }
        }
        method(n, "set", 3) { _, a, _ ->
            val s = st(a.arg(0)); val v = a.arg(2)
            when (str(a.arg(1))) {
                "currentTime" -> s.setCurrentTime(num(v))
                "volume" -> s.setVolume(num(v))
                "muted" -> s.setMuted(JS.toBoolean(v))
                "playbackRate" -> s.setPlaybackRate(num(v))
                "defaultPlaybackRate" -> s.setDefaultPlaybackRate(num(v))
            }
            Undefined
        }
        method(n, "ranges", 2) { _, a, _ ->
            val s = st(a.arg(0))
            ranges(when (str(a.arg(1))) { "buffered" -> s.buffered(); "seekable" -> s.seekable(); else -> s.played() })
        }
        method(n, "play", 3) { _, a, _ ->
            val res = a.arg(1); val rej = a.arg(2)
            st(a.arg(0)).play(PlayWaiter({ call(res, Undefined, arrayOf()) }, { name, msg -> call(rej, Undefined, arrayOf(name, msg)) }))
            Undefined
        }
        method(n, "pause", 1) { _, a, _ -> st(a.arg(0)).pause(); Undefined }
        method(n, "load", 1) { _, a, _ -> st(a.arg(0)).load(); Undefined }
        var logged = 0
        method(n, "log", 1) { _, a, _ -> if (logged++ < 80) mgr.log("media: js " + str(a.arg(0)).take(200)); Undefined }
        method(n, "canPlayType", 1) { _, a, _ -> mgr.support.canPlayType(str(a.arg(0))) }
        method(n, "isTypeSupported", 1) { _, a, _ -> mgr.support.isTypeSupported(str(a.arg(0))) }
        // navigator.mediaCapabilities.decodingInfo(contentType, mse, width, height, frameRate, bitrate) -> "<supported><smooth><powerEfficient>" as 0/1
        method(n, "decodingInfo", 6) { _, a, _ ->
            val d = mgr.support.decodingInfo(str(a.arg(0)), a.arg(1) == true, num(a.arg(2)).toInt(), num(a.arg(3)).toInt(), num(a.arg(4)), num(a.arg(5)).toLong())
            (if (d.supported) "1" else "0") + (if (d.smooth) "1" else "0") + (if (d.powerEfficient) "1" else "0")
        }

        // ---- MediaSource
        method(n, "mseCreate", 0) { _, _, _ ->
            val ms = mgr.newMediaSource()
            ms.onInit = { _, d ->
                // the init segment's duration stands unless the page set one; none known: unbounded until the page says
                if (ms.durationSec.isNaN()) { ms.durationSec = if (d > 0) d else Double.POSITIVE_INFINITY; ms.setEnded(ms.ended) }
            }
            ms.id.toDouble()
        }
        method(n, "mseRegisterUrl", 2) { _, a, _ -> mgr.registerUrl(str(a.arg(0)), num(a.arg(1)).toInt()); Undefined }
        method(n, "mseRevokeUrl", 1) { _, a, _ -> mgr.revokeUrl(str(a.arg(0))); Undefined }
        method(n, "mseState", 1) { _, a, _ -> mgr.mediaSource(num(a.arg(0)).toInt())?.readyState ?: "closed" }
        method(n, "mseSetState", 2) { _, a, _ ->
            mgr.mediaSource(num(a.arg(0)).toInt())?.let { ms -> val s = str(a.arg(1)); ms.readyState = s; ms.setEnded(s == "ended") }
            Undefined
        }
        method(n, "mseGetDuration", 1) { _, a, _ -> mgr.mediaSource(num(a.arg(0)).toInt())?.durationSec ?: Double.NaN }
        method(n, "mseSetDuration", 2) { _, a, _ -> mgr.mediaSource(num(a.arg(0)).toInt())?.let { it.durationSec = num(a.arg(1)); it.setEnded(it.ended) }; Undefined }
        fun sbOf(id: Any?): MseSourceBuffer? { val i = num(id).toInt(); return mgr.mediaSource(i / 1000)?.buffers()?.firstOrNull { it.id == i } }
        method(n, "mseAddBuffer", 2) { _, a, _ ->
            val ms = mgr.mediaSource(num(a.arg(0)).toInt()) ?: throw typeError("MediaSource is closed")
            val t = MediaType.parse(str(a.arg(1))) ?: throw typeError("bad type")
            try { ms.addBuffer(t).id.toDouble() } catch (e: IllegalStateException) { throw typeError(e.message ?: "cannot add a SourceBuffer") }
        }
        method(n, "mseRemoveBuffer", 1) { _, a, _ -> sbOf(a.arg(0))?.let { b -> mgr.mediaSource(b.id / 1000)?.removeBuffer(b) }; Undefined }
        var job = 0
        method(n, "mseAppend", 2) { _, a, _ ->
            val sb = sbOf(a.arg(0)) ?: throw typeError("SourceBuffer was removed")
            val src = TypedArrays.bytesOf(a.arg(1)) ?: ByteArray(0)
            val bytes = src.copyOf()
            val ms = mgr.mediaSource(sb.id / 1000) ?: throw typeError("MediaSource is closed")
            try { ms.reserve(bytes.size.toLong()) } catch (e: QuotaExceeded) { return@method "QuotaExceededError" }
            val j = ++job
            mgr.mseWork {
                val err = try { sb.append(bytes); null } catch (e: DemuxError) { e.message ?: "bad media segment" } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }
                if (err != null) mgr.log("media: append to ${sb.type.mime} failed: $err")
                mgr.post { mgr.mseSink?.invoke("append", sb.id, "$j|${err ?: ""}") }
            }
            j.toDouble()
        }
        method(n, "mseRemove", 3) { _, a, _ ->
            val sb = sbOf(a.arg(0)) ?: throw typeError("SourceBuffer was removed")
            val s = (num(a.arg(1)) * 1e6).toLong(); val e = if (num(a.arg(2)).isInfinite()) Long.MAX_VALUE else (num(a.arg(2)) * 1e6).toLong()
            val j = ++job
            mgr.mseWork { sb.remove(s, e); mgr.post { mgr.mseSink?.invoke("remove", sb.id, "$j|") } }
            j.toDouble()
        }
        method(n, "mseAbort", 1) { _, a, _ -> sbOf(a.arg(0))?.abort(); Undefined }
        method(n, "mseBuffered", 1) { _, a, _ -> ranges(sbOf(a.arg(0))?.buffered() ?: emptyList()) }
        method(n, "mseSetOffset", 2) { _, a, _ -> sbOf(a.arg(0))?.timestampOffsetUs = (num(a.arg(1)) * 1e6).toLong(); Undefined }
        method(n, "mseSetWindow", 3) { _, a, _ ->
            sbOf(a.arg(0))?.let { it.appendWindowStartUs = (num(a.arg(1)) * 1e6).toLong(); it.appendWindowEndUs = if (num(a.arg(2)).isInfinite()) Long.MAX_VALUE else (num(a.arg(2)) * 1e6).toLong() }
            Undefined
        }
        method(n, "mseSink", 1) { _, a, _ ->
            val fn = a.arg(0)
            mgr.mseSink = { kind, id, detail -> call(fn, Undefined, arrayOf(kind, id.toDouble(), detail ?: JSNull)) }
            Undefined
        }
        global.defineData("__media", n, PWC)

        MediaApis::class.java.getResourceAsStream("/app/palladium/media-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { c -> isolate { evalScript(c, "media-prelude.js") } }
    }
}
