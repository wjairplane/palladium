# Audio and video (`<video>`, `<audio>`, Media Source Extensions)

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, kept current at every commit. Rules this was built under: no third-party libraries (platform `android.media`
and our own Kotlin only), the engine stays platform-independent (`-Xjdk-release=17`), media bytes go through our `HttpClient`, every player is released with
its element or page, never `System.gc`.

## Layers

```
page script            media-prelude.js           HTMLMediaElement members, TimeRanges, MediaError, MediaSource, SourceBuffer, URL.createObjectURL(mediaSource)
                       MediaApis.kt (js/dom)      `__media` natives over the page's MediaManager (installed only if the platform has media)
engine (pure Kotlin)   media/MediaElementState    one element: network/ready state, events in the standard's order, play() promises, autoplay policy, tick
                       media/MediaManager         per Page: states, timers, MediaSource registry, the few-decoders cap, release; implements MediaEnv
                       media/MediaApi             MediaPlatform / MediaPlayer / PlayerListener / ByteSource / PlayerSource: the contract with the platform
                       media/HttpRangeSource      progressive bytes: Range requests of 512 KB through HttpClient, LRU blocks, read-ahead thread
                       media/Mp4Parser, WebmParser, Mse, Samples   demuxers + MediaSource buffers (TrackBuffer, MseSourceBuffer, MseMediaSource)
                       media/MediaMime            canPlayType / isTypeSupported from the platform's decoder list
                       media/MediaControls        geometry + hit kinds of the native control bar; paint in Painter (paintVideo/paintAudio/drawControls)
                       media/FakeMedia            FakeMediaPlatform: decodes nothing, a test (or PALLADIUM_MEDIA=fake on desktop) says what the decoder reports
app (Android)          AndroidMedia.kt            AndroidMediaPlatform: MediaCodecList for canDecode, containers MediaExtractor opens
                       CodecPlayer.kt             one player: MediaExtractor/StoreSource -> MediaCodec (ByteBuffer) -> Bitmaps + AudioTrack, one thread
```

Without a `Platform.media` (desktop, tests) the old stub in `net-prelude.js` stays ("a browser that decodes nothing": `canPlayType` gives "", `play()` rejects
NotSupportedError); `MediaElementsTest` still describes it.

## The element (MediaElementState)

* Created lazily by `MediaManager.stateFor(element)`: when a script touches a member, when script sets `src` / adds a `<source>` (the DOM hooks in `ScriptRunner`),
  or when the painter first paints the element (so a page without scripts plays too, and a video that is never near the viewport never loads).
* `load()` / new `src`: abort, `emptied`, reset, `loadstart`, then the selection runs as a task: `src` or the `<source>` children in order (a `type` the
  platform cannot play is skipped with `error` at the `<source>`; a failing open moves to the next). `preload="none"` waits (networkState IDLE, `suspend`) until `play()`.
* Platform callbacks (`PlayerListener`): `metadata` (durationchange, loadedmetadata, resize), `firstFrame` (loadeddata), `waiting`, `seeked`, `ended`, `error`, `progress`,
  `frame` (repaint only), `pausedByPlatform` (audio focus). They are dropped if they come from a player the element has given up (generation counter).
* readyState is recomputed from the player's `buffered()` and position at every callback and every 250 ms tick: HAVE_CURRENT_DATA after the first frame, FUTURE_DATA
  with any data ahead, ENOUGH_DATA with 3 s ahead or the whole file. Transitions fire `canplay`, `playing` (if not paused), `canplaythrough`, `waiting`.
* `play()` returns a Promise: resolved at `playing`, rejected `NotAllowedError` (Chrome's autoplay policy: **unmuted play needs a user gesture**; "sticky activation": any
  tap or key in this page or a parent since it loaded; muted play, a video with no audio track and volume 0 are allowed), `NotSupportedError` (no source / format),
  `AbortError` (pause or a new load first). `autoplay` waits for canplay and follows the same policy.
* Events are always asynchronous: `MediaEnv.fire` posts to the script thread (`ScriptRunner.runEvent`), so order is the order of the calls. `timeupdate` about every 250 ms
  while playing, `progress` when the buffered end moves, `suspend` when everything is here, `ratechange`/`volumechange` only on change.
* The element is **paused and, after 5 s, its player released** when it leaves the document (`MediaElementState.tick`), the state is dropped by the manager's sweep after 10 s
  (strong references only; a weak map would trip `LayoutCostGuardTest`, see NOTES-memory.md). At most `MediaManager.MAX_PLAYERS` (4) players per page: opening a fifth releases the
  oldest paused one (a released element reloads at `play()`). `Page.retire/shutdown` release everything; `Page.setScriptsVisible(false)` (app in the background, tab hidden) pauses.
* Diagnostics, one set per element in the log: `media: #1 open <url> (video)`, `media: #1 metadata: <vcodec> / <acodec> WxH duration N s, decoder <name>`,
  `media: #1 first frame after N ms (<codec> <decoder>)`, and on release `media: #1 release (<why>) | <url> | codec | decoder | first frame N ms | decoded N | stalls N | dropped N`.
  Also `... source <url> skipped: ...`, `... open failed`, `... error <code>: ...`, `... autoplay blocked`, `... paused (app in the background | audio focus lost)`, `media: append to <type> failed`.
  Private tabs hide them (`MainActivity.PRIVATE_LOG_PREFIXES`).

## Drawing (why bitmaps through the page's own paint)

The decoder writes **ByteBuffer** output (no Surface). `CodecPlayer` converts only the frame that is due (`getOutputImage` -> `YuvConverter`, BT.601/709, every `step`th pixel so
the result is at most 960 px wide: 1080p becomes 960x540) into one of three rotating ARGB Bitmaps and publishes `VideoFrame(bitmap)`; `listener.frame()` -> `Page.requestRepaint()`
(a repaint-only path: frames ask their parent, the top page's `onRepaint` -> `TabListener.onRepaint` -> `PageView.invalidate()`; no layout). `Painter.paintVideo` draws it with
`drawImage` inside the content box, clipped, `object-fit` honoured, over a black fill; before the first frame the poster (or black) shows; a decode error shows "This video can't be played".

Why not a TextureView/SurfaceView overlay: the page's content is painted by `PageView.onDraw`; a view on top would ignore the page's clips (`overflow:hidden`, rounded corners,
sticky headers and menus drawn over the video, iframe boxes), would have to follow scrolling, pinch zoom and every layout change from outside the paint, and a video inside an
iframe (YouTube) would need its screen rectangle through every frame level. With the bitmap in the page's paint all of that is free and scrolling stays as smooth as before (a
frame costs one conversion on the player thread, never a layout). The price: CPU conversion (no zero-copy), a lower resolution cap, and a full-page repaint per video frame while one
plays (a page with a heavy paint will drop frames: see "Not done").

## A/V sync and the player loop (CodecPlayer)

One thread per element (`palladium-player-#N`) runs commands, feeds and drains both decoders, paces pictures and watches for stalls; nothing blocks it except the network read
inside MediaExtractor (reported through `BytesDataSource` so a wait longer than 200 ms becomes `waiting`/`playing`).

* Master clock: with sound, the **AudioTrack playback head** (`startPts + head frames / rate`, `headBase` after each flush); without sound a system clock (`WallClock`, stopped
  during network waits). Audio is decoded by MediaCodec to PCM, written `WRITE_NON_BLOCKING` (a buffer stays pending until fully written); the track starts only when ~100 ms are
  queued, so playback begins with sound and picture together.
* Video: the first frame after open/seek is shown at once (also when paused). Later frames wait until the clock reaches their time (-8 ms); a frame more than 90 ms late is
  **dropped** (counted) unless nothing was shown for 150 ms. After a seek, frames before the target are decoded (they are the references) and thrown away.
* Seek: flush both codecs (restart after EOS), `SampleSource.seek` to the key frame at or before the target, AudioTrack flush; `seeked` when the first picture at the target is shown.
  An MSE seek into an unbuffered range waits (`StoreSource.pendingSeek`) until the page appends data there.
* Starvation: no samples (MSE) and nothing decoded for 300 ms, or audio below 50 ms queued, stops the clock (`waiting(true)`, the element's `stalls++`); it resumes with ~100 ms
  buffered (`waiting(false)`).
* Volume `AudioTrack.setVolume`, rate `PlaybackParams` (only when not 1.0: setting them can start a paused track on some devices), muted = volume 0. **Audio focus** is requested when
  playing with sound (not for muted video) and abandoned on pause; losing it pauses and the page sees `pause`.
* Samples come from `ExtractorSource` (progressive: one MediaExtractor per track over `BytesDataSource`/`HttpRangeSource`) or `StoreSource` (MediaSource: the engine's `TrackBuffer`).
  Only codecs `platform.canDecode` accepts are used; a file with an undecodable video track still plays its audio.

## Media Source Extensions

* `MediaSource`/`SourceBuffer`/`SourceBufferList` are JS classes (media-prelude.js) with the standard's states, events (`sourceopen`, `updatestart`, `update`, `updateend`, `error`, `abort`,
  `sourceended`, `addsourcebuffer`...) and DOMExceptions (`InvalidStateError`, `NotSupportedError`, `QuotaExceededError`, `TypeError`). `appendBuffer`/`remove` run on a media thread
  (`MediaManager.mseWork`) and complete through `mseSink`. `URL.createObjectURL(mediaSource)` makes a `blob:` URL registered to the MediaSource; the element's `src` then opens a
  `PlayerSource.Stream` and `sourceopen` fires.
* Demuxers (engine, no JS): **`Mp4Parser`** fragmented MP4 (`moov`: `avcC`/`hvcC`/`av1C`/`vpcC`/`esds`/`dOps`, `mvex` defaults; `moof`: `tfhd`/`tfdt`/`trun` with all flag combinations; H.264/H.265 sample
  NAL lengths rewritten to start codes; bytes in any pieces; a `moof` waits for the data it points at). **`WebmParser`** (EBML flat parse: Segment/Tracks/Cluster/SimpleBlock/BlockGroup,
  unknown-size clusters, VP9/VP8/AV1, Opus (OpusHead + delay + preroll), Vorbis (Xiph-laced headers); laced blocks are refused). Both tested on ffmpeg-made fixtures.
* `MseSourceBuffer.commit`: samples of an append replace the buffered range they overlap (and dependents up to the next key frame), `timestampOffset` and the append window apply,
  `TrackBuffer.ranges()` merges gaps under ~2 frames, `buffered` is the intersection over SourceBuffers, extended to `duration` after `endOfStream`. The init segment's duration is used if the page set none
  (+Infinity when the file has none). Quota 96 MB: before refusing (`QuotaExceededError`) data played more than 10 s ago is dropped.
* `MediaSource.isTypeSupported` needs a container we demux (mp4/webm) and codecs the device decodes (`MediaSupport.codecMime` -> `MediaCodecList`), and refuses a codec in the wrong container.
  `canPlayType` answers "probably" (container + all codecs decodable), "maybe" (container only), "".
* **EME is out of scope**: `navigator.requestMediaKeySystemAccess` rejects `NotSupportedError`; encrypted tracks (`encv`/`enca`) are ignored.

## Controls

`controls` shows a bar (video: bottom 40 px over a gradient, audio: the whole 300x54 box): play/pause, `m:ss / m:ss`, seek bar (buffered, played, thumb), mute. Always visible (no auto-hide). The painter
announces `MediaControlTarget` hit areas; `HitTest` turns the topmost into a `MediaHit` (control kind + position along the seek bar) kept in `Page.lastControlHit`; `Tab.click` runs the page's click handlers first,
then (unless prevented) `Tab.mediaTap` performs it (a tap on the picture itself toggles play).

## Tests

`MediaStateTest` (state machine, manual clock), `MediaDemuxTest` (MP4/WebM on `src/test/resources/media`, made with ffmpeg: `frag-av.mp4` 26 KB H.264+AAC two fragments, `av.webm` 16 KB VP9+Opus, `plain.mp4` 8 KB unused so far),
`MediaSourceTest` (buffers, ranges, remove, offsets, quota, canPlayType, isTypeSupported), `MediaScriptTest` (page scripts over the fake platform: members, events, promises, progressive Range
requests, MediaSource append/endOfStream/errors, EME rejection, release on shutdown, the player cap), `MediaPaintTest` (frame/poster/controls painting, control hit testing, tap toggling), `MediaElementsTest` (the no-platform stub).
Android code is only compiled against `android.jar` in this environment (no emulator here): `CodecPlayer` has not run on a device yet.

## First device run (1733366, Samsung SM-S926N) and what changed after it

* Worked: c2.exynos.h264.decoder + c2.android.aac.decoder open; a data: probe video gave its first frame in 72-219 ms; a real NYT 720p MP4 played and was released on navigation.
* **Empty src** (BBC sets `src=""` after a data: probe): resolved against the page it fetched the page and MediaExtractor failed ("Failed to instantiate extractor"). Now `src=""` fires `error` (code 4) with no fetch, no src and no `<source>` is no load, and `MediaManager.open` refuses a `text/*`/HTML/JSON response or one starting `<!doctype`/`<html` before any decoder sees it.
* **Slow progressive start** (NYT MP4: metadata after 12.7 s, first frame after 13.8 s): blocks are 1 MB, per-block locks (the reader, the read-ahead and a **tail prefetch** run in parallel; the tail is where an MP4's `moov` usually is), and the first-frame/release lines end with `N range requests, N KB, N ms in the network`. Whether this fixes the 12 s is for the next device run to say.
* **YouTube** with a referrer: the embed shows the title and a play triangle (the player is up; without a referrer it is Error 153). The tap went to `.html5-video-player video`, a 411x792 absolute box with its centre at y=-1386, so nothing was hit. The steps now tap the player itself. New diagnostics: `media: js canPlayType/isTypeSupported/requestMediaKeySystemAccess ...` (first 80 per page), `media: #N element created ...`, `media: #N play() ...`, `js: youtube player response: HTTP n, playabilityStatus=..., streamingData=..., serverAbrStreamingUrl=...` (the body is never logged), and `net:` lines for youtube.com / googlevideo.com in the self-test. Not reproducible here (Google blocks this container).
* The plan's W3C (Cloudflare) and Wikipedia steps are replaced by samplelib.com pages (plain `<video controls preload=none>` and `<audio controls>`: MP4, WebM, MP3).
* The grey square in the Wikipedia toolbar is not media: a toolbar icon drawn with a CSS mask is painted as a solid square.

## Not done / known limits

* **Fullscreen** (button and `requestFullscreen`) and Picture-in-Picture; subtitles (`<track>`); `srcObject` with a MediaStream; HLS/DASH manifests as `src` (MSE pages work); `captureStream`; `audioTracks`/`videoTracks`.
* Non-fragmented MP4, laced WebM blocks and `elst` edit lists in MediaSource streams; rotation metadata; HDR; 10-bit.
* Pictures are CPU-converted and capped at 960 px; every video frame repaints the whole page (a heavy page will drop video frames; the next step would be to repaint only the video's rectangle or move to a Surface).
* Progressive `buffered` is estimated from downloaded bytes (bytes/size x duration); `seekable` is `[0, duration]`.
* Whether a codec plays depends on the device's MediaCodecList (HEVC/AV1/VP9 vary); an unplayable `<source>` falls to the next, a lone `src` ends with `error` (MEDIA_ERR_SRC_NOT_SUPPORTED).
* YouTube: not verified (this build environment is blocked by Google's "unusual traffic" page). The top-level embed address shows **Error 153** (no embedding Referer) before any media code runs; the plan has a step that loads the embed
  with a Referer (`referrer` in a plan step) and taps the play button. YouTube's current players may also use SABR (a protobuf streaming protocol over POST) and BotGuard tokens: if the log shows no `media: ... open blob:` after the tap, that is the next thing to look at.

## YouTube after the second device run (b388f81) and the capability answers

* **The 400s were ours: fractional window sizes.** Every youtubei POST (player, next, log_event, qoe) was answered 400 `Invalid value at 'context.client.screen_width_points' (TYPE_INT32), 392.72727272727275`
  (and `window_width_points`): `innerWidth`/`outerWidth`/`screen.width`/`availWidth` returned the phone's CSS width unrounded (1440 px at density 3.5 = 411.43) and YouTube posts them as int32. They are whole numbers now (Chrome's long
  attributes; `visualViewport` stays exact). Found on the Android emulator (density 2.75 gives 392.727) with the new log line `js: youtube HTTP 400 for POST ...: request body N bytes (gzip), answer: <the server's error>`; the body was
  never malformed (YouTube gzips it itself in script; a Chromium recording has the same headers and gzip magic). `YtProbe` (desktop) loads the embed with a Referer, taps, and dumps the youtubei requests and answers
  (`DW=392.727 DPR=2.75 DUMP=googlevideo PALLADIUM_MEDIA=fake java -cp ... app.palladium.desktop.YtProbe <url> <referrer> <wait> <wait> movie_player`).
* **How far playback gets from this container**: player 200 (playabilityStatus OK, `serverAbrStreamingUrl`), `media: #N play()`, `open blob:` (the MediaSource), two SABR POSTs to googlevideo (1.1 KB redirect part, 151 B part), then a second
  player call that answers UNPLAYABLE "Video unavailable / This content isn't available". Chromium 153 (Playwright) from the same address does exactly the same (same sizes: 1120 and 151 bytes, same second player answer), so this is the
  datacenter address, not the engine. The Waa/GenerateIT (BotGuard) POSTs answer 200 (phone and desktop). Whether the media itself then streams (SABR parts, `appendBuffer`) is for a run from a residential address.
* **Type probes follow Chromium** (`CodecSpec`, `MediaSupport`): codec strings are validated like Chromium's parsers and checked against the platform's profile/level lists (`MediaPlatform.decodes`; Android: `MediaCodecList` profileLevels,
  FakeMediaPlatform: `specFilter`). Chromium 153 ignores `width`, `height`, `framerate`, `bitrate`, `channels`, `eotf`, `decode-to-texture`, `cryptoblockformat`, `experimental`, `tunnelmode` in isTypeSupported/canPlayType (all true
  with `width=99999`), so they are ignored here; sizes and rates are answered by `navigator.mediaCapabilities.decodingInfo` (`MediaSupport.decodingInfo`, `MediaPlatform.canDecodeSize` / `isHardwareDecoder`).
  MSE without `codecs` is false (as in Chromium).

## YouTube playback controls, December 19

Both Android steps open the same embed URL as a top-level document. Step 15 uses the plan's explicit test referrer and played on the S24 (a75c939). Step 18 has no referring page and showed Error 153, the expected negative control. These steps test playback and the player's response to a missing referrer. Neither exercises a nested browsing context.

For real frames, IframeTest serves an embedding page and child documents on two local HTTP origins. The engine previously ignored the iframe's referrerpolicy attribute during src navigation. The request and child document now use the same policy captured when the navigation starts, falling back to the embedding document's policy for an absent or invalid attribute. This change does not alter either direct navigation above.

## Progressive startup on the S24, December 21

The MP4 opened at 03:08:14.166 and reported metadata 7.46 s later. WebM took 17.46 s to metadata
and never displayed a frame before navigation. These measurements include network waits.

HttpRangeSource now requests 256 KiB before returning to the extractor, down from 1 MiB on range-capable
servers. Tail prefetch can start then. Read-ahead requests the remaining 768 KiB of the first MiB separately
and subsequent blocks stay at 1 MiB. This adds one request for full playback of a longer file. The metadata
preload budget is unchanged. HttpRangeSourceTest checks request order and byte integrity locally. Actual
startup times and stalls still need measuring on the phone.

## S24 preview 98fb4b3, December 22

Both sample videos played. From play to first frame, MP4 took 4.60 s and WebM 8.65 s. Both started inside the original wait. Network conditions varied between runs. The YouTube playback step skipped the tap because the visible control failed the new hit check. The December 21 run hit a 72 by 72 div with a button action at the center. Count a skipped tap as untested playback.
