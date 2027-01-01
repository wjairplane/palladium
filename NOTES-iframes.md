# iframes: real nested browsing contexts

Branch `claude/vibrant-pascal-rjo805`. Why: on the device Google sent the user to its reCAPTCHA page (`/sorry/index`); the checkbox lives in an
`<iframe src="https://www.google.com/recaptcha/api2/anchor?...">`, and every iframe used to be an empty box (`iframe.contentWindow` was undefined), so the
user could not go on. iframes are also what YouTube embeds, sign-in widgets, maps and ads are made of.

## Design

**A frame is a `Page`.** Each `<iframe>` gets a `FrameContext` (in `Frames.kt`, owned by the `FrameSet` of the page whose document holds the element). The
context holds the document shown now (`FrameContext.page`, replaced by every navigation) and one `WindowProxy` for the life of the context. The frame's page is
an ordinary `Page`: its own `Document`, style, layout (`RenderTree`), images, web fonts, `ScriptRunner` and realm, loaded through the host's `HttpClient`
(cookies, cache and the user agent are the host's), with `parentPage`, `frameContext`, `frameDepth` set. What makes a frame tree one unit:

* **One script thread.** A frame's `ScriptRunner` is built on the parent's executor (`ScriptRunner(page, shared)`; `ownsExecutor` false: it never shuts it down), so
  all windows of a page run on the one `palladium-js` thread and can call each other's functions directly (a `Closure` calls through its own realm's VM, which is
  how a parent calls into a frame). Ad scripts that touch `iframe.contentWindow.document` therefore work with plain objects, no marshalling.
* **One lock.** `Page.monitor` is the top page's own object for every page of the tree. Everything that was `synchronized(page)`/`@Synchronized` in `Page`,
  `ScriptRunner` and `PageLayout` now uses `monitor`: a script of any frame, any layout of any frame and the host's reads exclude each other, as for one page.
* **One budget.** While a task of one window runs, the realms of the other windows of the tree (that are not running a task of their own) get the same
  deadline (`ScriptRunner.siblingBudgets`), so a loop inside a function that a parent called in its frame still ends. A `Realm.interrupted` stop reaches every
  realm through `Page.stopScripts()`/`shutdown()`, which walk the frames: **the memory guard (`Memory.check`/`outOfMemory`/`Tab.outOfMemory`) stops frame scripts too.**
* **Layout.** The frame's box size comes from the host's layout (`ReplacedBox.contentW/contentH`; `width`/`height` attributes, CSS, default 300x150, the UA's
  `2px inset` border all apply as for any replaced box). After each layout of the host (`Page.layoutNow`) and when only a frame changed (`ensureLayout`:
  `frames.needsLayout()`), `FrameSet.layoutChildren` gives each frame its size (`deviceWidth/Height`; no viewport meta, scale 1) and lays it out; the host is *not* laid
  out again when only a frame changed (a frame's `onInvalidate` calls `host.frameInvalidated()`: dirty, redraw; `treeStillCurrent()` then clears the dirty flag).
* **Paint and hit test** go through `PaintHost.paintFrame(e, g, w, h, opts)`: the frame's tree is painted clipped to the content box, translated to its corner, scrolled
  by the frame's own `scrollX/Y`, with a transparent canvas (`PaintOptions.transparent`: no white fill; a white UA `canvas` background is not painted and the body's
  background propagates to the frame's canvas). A hit-testing `HitGfx` inverts its transform and asks the frame's page (recursively), so `Page.hitTestTree` returns a node of
  the frame's document. `intoFrames = false` stops at the `<iframe>` element (script `elementFromPoint`, which must not hand the parent a node of another realm).
* **Loading.** Parse-time iframes start at `Page.afterParse` (`frames.start()`, before the page's own scripts run), script-made ones when inserted
  (`InsertionHook.inserted`) and on `src`/`srcdoc` changes (`attributeSet`); the fetch runs on the host's pool, the response is parsed on that thread and the new page announces itself
  as the shown document as soon as it is parsed (`Page.onParsed`, before its scripts run, so `window.parent` works and the parent can already post to it); the previous
  document is released. `load` is fired at the iframe element when the frame's load is done. The host's load waits for its frames (a bare page: up to `scriptTimeoutMs`, so
  tests and the desktop tool are deterministic; a live page: `FRAME_WAIT_MS` = 3 s, the frames carry on and appear when they arrive). `X-Frame-Options` and CSP `frame-ancestors` are honoured
  (a refusing response leaves the frame blank, logged as `frames: ... refused to be framed`); non-HTML (downloads, 4xx/5xx) are not shown.
* **about:blank is synchronous.** An iframe with no `src` has no document until something asks (`contentWindow`, `contentDocument`): then an initial blank document with a
  realm is made on the spot (script thread), `document.open()/write()/close()` replace its content (frame documents only; scripts in the written markup run), and a
  later navigation of the frame replaces it while the `WindowProxy` stays. Frames without scripts have no realm at all until a script asks for their window (`ScriptRunner.ensureRealm`).
* **JS surface.** `HTMLIFrameElement`: `contentWindow`, `contentDocument` (same origin only, else null), `srcdoc`, `sandbox`, `allow`, `name`, `allowFullscreen`, `width`/`height` (`FrameApis`).
  Window: `parent`, `top`, `frames` (the window itself, as on the web: `frames[i]`/`window[i]` are accessor properties kept in step with the frame list, `frames.length`), `length`, `frameElement` (same-origin parent only), `name` (the iframe's), `postMessage`, `structuredClone`.
  `WindowProxy` (`js/dom/WindowProxy.kt`) forwards every operation to the current global for a same-origin caller (origin = scheme+host+port from `Page.origin()`; opaque origins match nothing, not even each other)
  and for any other caller allows only `postMessage`, `location` (assign `href`, `replace`), `closed`, `frames`, `length`, `parent`, `top`, `opener`, `window`, `self`, `focus`, `blur`, `close` and the indexed child frames;
  everything else throws a `DOMException` `SecurityError` in the *caller's* realm. Realm to page mapping: `Realm.hostPage`, `global.host`.
* **postMessage** (`Page.postMessage` → `ScriptRunner.deliverMessage`): the target origin is checked (`*`, `/`, a URL; a mismatch drops the message silently), the data is **structured-cloned into the receiver's realm** at the
  call (`StructuredClone`: primitives, wrappers, Date, RegExp, Array, plain objects, Map, Set, Error, ArrayBuffer, typed arrays, cycles; functions, symbols, DOM nodes, windows throw `DataCloneError`; also the new global `structuredClone`),
  and a `MessageEvent` (`data`, `origin` = the sender's origin, `source` = the sender's window as the receiver sees it, `ports`) is dispatched as a task of the target window. `MessagePort`s in the transfer list come along:
  a port of the receiver's realm replaces them and the old one forwards both ways (`net-prelude.js`: `_forward`, `_peerDeliver`), so a `MessageChannel` can be handed to a frame.
* **Input.** `Tab` routes by `pageOf(node)` (the page that owns the node's document, `Document.owner`): the tap's click goes to the frame's own page (the parent's document sees no click), its default action uses the
  frame's base URL, a link or form with no `target` navigates the frame (`Page.navigationTarget`: `_self`, `_parent`, `_top`, `_blank`, a frame name), `_top` and a tap-less `top.location` from a frame of another origin are guarded
  (below). Focus: `Tab.focused` follows the chain (the iframe is the parent's `activeElement`, the field the frame's), `focus()` blurs in the old document and focuses in the new one, `userInput`/`pressKey`/`typeInto`/Enter/submit go
  to the field's own page. `Page.absoluteRect(e)` gives any element's box in top-document coordinates through the frames (the Android editor and `ensureVisible` use it). A drag that starts inside a frame scrolls the frame's document
  first (`FrameContext.scrollBy`; `PageView.scrollFrames`).
* **Sandbox.** Without `allow-scripts` the frame's page has `javascriptEnabled = false` (no scripts, no realm); without `allow-same-origin` its origin is opaque (`"null"`): the parent cannot reach it and it cannot reach the parent. Top navigation from a
  sandbox needs `allow-top-navigation` (or `-by-user-activation` and a tap). Not honoured: `allow-forms`, `allow-popups`, `allow-modals`, `allow-pointer-lock`, the `allow` (permissions policy) and `csp` attributes.
* **Top navigation by a frame of another origin** (`top.location = url` from an ad, the classic redirect) is dropped unless the user tapped in that frame in the last 5 s (`Page.markActivated`, set by `Tab.click`).
* **Teardown.** An iframe that leaves the document is closed at the host's next layout (`FrameSet.sweep`): its scripts and timers stop, its fetches are cut, `Page.release()` drops the document, tree and images, and `FrameContext.page` is cleared so a window object a script
  still holds does not keep the document alive (test: the frame's `Page` is collectable). A navigating or closing host retires/releases its frames with it (`retire`, `release`, `shutdown` walk `FrameSet`).

## Limits (protect a 512 MB heap)
* `FrameLimits.MAX_DEPTH` = 5 levels (a frame at depth 5 makes no frames of its own: they stay blank, `contentWindow` is null) and `MAX_FRAMES` = 30 per page tree (the 31st and later stay blank, logged once per frame).
* Each frame has its own fetch pool of 3 threads (the page's has 10) and shares the page's script thread. A frame of another origin than the top page (`Page.thirdParty`: ads, widgets) gets half the script time budget and its long tasks are never extended on a live page,
  so one cannot hold the shared thread for long.
* A frame with no scripts has no realm (no builtins, no DOM bindings): about 0.4 MB per frame instead of a few MB.

## Verified
* `IframeTest` (engine, local HTTP servers on two origins): own document/realm, SecurityError and allowed names across origins, postMessage round trip with `origin`/`source`, target-origin mismatch, structured clone into the receiver's realm, MessagePort transfer, script-made frame with synchronous
  blank document and `load`, `frames`/`length`/`name`/`frameElement`, `src` change, removal (timers stop, the page is collectable), srcdoc, sandbox, depth and count limits, frame size from attributes/CSS, painting inside the box (clip + offset), frame scrolling, hit tests at the right coordinates (also scrolled), tap and typing and links through `Tab`
  (the frame's handler runs, the parent sees no click, `_top` navigates the tab), top navigation guard.
* Desktop (LoadProfile, PNGs compared with Chromium via Playwright): a local page with same-origin, cross-origin, srcdoc, clipped-tall and sandboxed frames matches Chromium's layout;
  https://www.google.com/recaptcha/api2/demo shows the "I'm not a robot" box exactly where Chromium puts it (after the table-height fix below), and `PROFILE_TAPS='css=iframe[title*=reCAPTCHA] >>> css=#recaptcha-anchor@6000'`
  lands in the frame (`tap: ... <span id=recaptcha-anchor ...> | handlers: ran 3 ms, preventDefault`).
* Replays (this container, JIT cold, one run each, base = ce95d35): NYT total 14121 -> 14149 ms, scripts 13177 -> 13322 ms, heap after GC 274 -> 277 MB, script errors 3 -> 2 (geoedge's `contentWindow.document` no longer throws); BBC scripts 6089 -> 6063 ms, heap 101 -> 101 MB. The recorded
  snapshots have no ad frames (they were recorded before iframes existed), so ad cost is measured live on CNN (two Stripe fraud frames load): scripts 6729 -> 7183 ms (+7 %, inside run-to-run noise on this machine), heap after GC 410 -> 414 MB. Live NYT is a bot wall from this address, so live NYT ads could not be measured.

## Also changed on the way
* Percentage `height` on a `display: table` whose parent has a definite height is honoured (`LayoutEngine.definitePercentBase`): reCAPTCHA centres its checkbox with `display: table; height: 100%` + `table-cell; vertical-align: middle`.
* `Page.doc` is a property that sets `Document.owner`; `PaintHost.paintFrame` has the paint options; `Page.hitTestTree(..., intoFrames)`; `Page.ownerOf/absoluteRect/windowFor/navigationTarget`.
* Desktop harness: `PROFILE_TAPS` selectors take `css=` parts and `a >>> b` to reach into frames, `PROFILE_EVAL_FRAME=0.1` runs `PROFILE_EVAL` in a frame. Self-test: `tap-selector`/`type` selectors accept `iframe-selector >>> selector`; plan `2026-11-26a` adds the reCAPTCHA demo and a YouTube embed.

## What is missing / known gaps
* **Web Workers** exist now (NOTES-workers.md); with the realm and timer fixes above the reCAPTCHA demo opens its image challenge after the tap.
* **YouTube embed** (`/embed/ID` inside an iframe): the frame loads, runs 17 scripts without errors and builds `#movie_player` with its video container, but the player concludes "no codecs" (`getVideoData().errorCode` = `html5.missingapi`: `canPlayType()` answers "" and there is no `MediaSource`) and its error state is not drawn, so the frame is a black box of the right size: no thumbnail, title or play button. Opened as a top-level page it shows YouTube's own "Error 153" page like Chromium. (Claiming codec support to get the cued thumbnail would be a lie the first tap exposes; not done.)
* The host's `load` event does not wait for frame loads (frames run after the parent's own scripts on the shared thread; the Tab's load waits up to 3 s). `window[n]` on a real global (not through `frames`) is undefined; named access `window.frameName` is not implemented.
* `loading=lazy` loads eagerly. `<object>`/`<embed>` documents and `<frame>`/`<frameset>` are not nested contexts. `document.domain`, `window.open`, `window.opener`, `history` of a frame (no entries: `pushState` changes only the frame's URL), `beforeunload`, Fullscreen API, permissions policy, `Content-Security-Policy` other than `frame-ancestors`, `Cross-Origin-Opener/Embedder-Policy`, storage partitioning, `localStorage` for opaque origins are not modelled.
* **Functions run in the realm they were made in.** `VM.call/construct/callArray/constructArray/superCall` only enter a closure inline (same VM, same frame loop) when `fn.realm === realm`; a closure of another window goes through `Closure.call` -> its own realm's `VM.callFunction`, so global lookups, `this` of sloppy functions, array literals and `new` use the callee's realm (`parent.log(x)` read the frame's globals before). A call into a realm whose VM is idle (a frame calling its parent, a MessagePort bridge delivering a message) ends with `Realm.foreignWork`: that window's script runner gets an event task, so timers and promise jobs the call queued there run (they used to wait for the window's next own task: reCAPTCHA's anchor stalled 10 s). Tests: `IframeTest.aFunctionResolvesGlobalsInTheRealmItWasCreatedIn`, `builtinsOfAnotherRealmMakeObjectsOfThatRealm`, `whatACallFromAFrameQueuesInTheParentRunsWithoutAnyOtherParentTask`.
* Frame window identity (2026-12-19). The global owns listeners. During dispatch the browser exposes the frame's stable WindowProxy through `this` for function listeners, `target`, `srcElement`, `currentTarget` and `composedPath()`. Native posted messages use the receiver's original `MessageEvent.prototype` even when page code replaces the constructor. See `IframeTest.postedMessagesUseTheReceivingRealmAndExposeTheFrameWindow`.
* The S24 run of a75c939 contained 16 frame error lines omitted from the summary. Ten were in advertising frames and six were TypeErrors reading `source` in the W3C step. The latter indicates an undefined base object. The log does not identify that object or establish a connection to event identity. Plan 2026-12-19a includes frame errors in the total and shows their subtotal separately. Compare individual log entries across versions because the counting method changed.
* A DOM node of a frame's document handed to the parent's realm keeps its wrapper from the realm that made it (`Node.userData` is one slot): methods work, `instanceof` across realms may not.
* The Android code (`PageView`, `MainActivity`, `SelfTest`) was edited but could not be compiled here (no Android SDK): review `PageView.scrollFrames`, `screenRectOf`, `MainActivity.longPress`'s base URL and `SelfTest.findAcrossFrames` on a device.
