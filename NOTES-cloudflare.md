# Cloudflare "Just a moment..." (managed challenge / Turnstile)

Branch `claude/vibrant-pascal-rjo805`. Report: on the phone https://www.w3.org/ served the challenge and its script threw, again and again,
`TypeError: Cannot read properties of undefined (reading 'prototype') (.../cdn-cgi/challenge-platform/h/g/orchestrate/chl_page/v1?ray=...:3:385149)`.

## What this container sees (2026-12-02)
- `curl` and our engine both get `403` + the challenge page from w3.org. **Headless Chromium (Playwright, mobile Chrome 140 UA, same viewport) does not pass either**: it runs the
  orchestrate script, loads the Turnstile widget frame and stops at the interactive "Verify you are human" checkbox (screenshot: needs a click, and the datacenter address
  probably forces that). So a pass cannot be demonstrated from here at all; the reference is "reaches the same state and makes the same requests as Chromium".
  Chromium's request sequence (w3.org): `GET /` 403, `GET orchestrate/chl_page/v1?ray=`, `POST fo/...` (page), `GET challenges.cloudflare.com/turnstile/v0/g/<id>/api.js`,
  `GET .../turnstile/f/av0/rch/<id>/<sitekey>/light/...` (the widget iframe), `POST .../fo/...` (frame), `GET .../i/...`, `GET .../pat/...` (401), `GET .../ci/...`, `POST .../fo/...`.

## What was missing (each found by tracing, not by guessing)
The script is a bytecode VM in generated JS (names change per request, strings are base64 + XOR). Tools added to find the cause, all off by default:
`JS_TRACE_UNDEF=1` (names of undefined globals read), `JS_TRACE_EMPTYERR=1` (the arguments of the function that made a message-less `new TypeError`: the VM's type assertions are
`G4(x){if (typeof x !== 'function') throw new TypeError; return x}`, so the argument says what the bytecode got instead of a function), `JS_TRACE_CALLS=1` + `JS_TRACE_DUMP=<file>`
(every native call with this/result type, tagged `T` top page / `F` frame), `JS_TRACE_READS`, `JS_TRACE_WINDOW`, `PROFILE_TP_CAP_MS=<ms>`, `PROFILE_PATCH_CMD`
(pipe a response through a command), `-Dpalladium.trace.terminated=1`. Comparison with Chromium: Playwright init scripts that log the same calls (`/tmp/claude-0/cf/pw*.js`, not committed).

| # | symptom | cause | fix |
|---|---|---|---|
| 1 | `reading 'prototype'` of undefined | **`ReadableStream` did not exist** (the script reads `ReadableStream.prototype`; no streams at all) | `streams-prelude.js`: ReadableStream (default + bytes), readers, controllers, WritableStream, TransformStream, queuing strategies, TextEncoderStream/TextDecoderStream, `ReadableStream.from`, async iteration, `tee`, `pipeTo`/`pipeThrough`. `Response.body`/`Request.body` are streams now. Also in workers |
| 2 | next: `RTCPeerConnection` undefined (the script builds a peer connection, a data channel and an offer) | no WebRTC objects | `webrtc-prelude.js`: RTCPeerConnection (+`webkit` name), RTCSessionDescription, RTCIceCandidate, RTCDataChannel, the events, RTCCertificate, RTCRtpSender/Receiver/Transceiver, RTCDtlsTransport/IceTransport/SctpTransport, RTCStatsReport. No media or network stack behind them: offers/answers are made, signalling state is kept, ICE gathering completes at once with no candidate (a machine with no usable interface), channels stay `connecting`. `createOffer` gives a plain description as Chrome does |
| 3 | `TypeError` with an empty message after `appendChild` of an iframe | the script makes an iframe with `sandbox` set (no `allow-scripts`) and reads `contentWindow.eval`, `contentDocument`, then removes it. Ours: a sandboxed no-script frame had **no window** (`eval` undefined) and `contentDocument` null; `iframe.sandbox` was a string | a script-less frame gets an inert realm made on demand (`Page.inertRunner`, no page code runs); `iframe.sandbox` is a real `DOMTokenList` (`add`, `contains`, `supports`...); a removed **blank** frame's window keeps its built-ins for whoever still holds it (`WindowProxy.detached`, weak from the frame context) |
| 4 | WeakMap lookups by window failed | inside a frame `window`, `self`, `frames`, `document.defaultView` were the raw global, not the object the parent gets from `contentWindow` | they are the frame's `WindowProxy` now |
| 5 | the Turnstile widget never appeared | `api.js` creates the widget `<iframe>` inside a **closed shadow root of a detached host**, then attaches the host. Frame discovery only walked light-DOM descendants | `FrameSet.start/elementsInserted` walk `deepDescendants()` |
| 6 | the widget frame loaded but the parent ignored its messages (`init`, `requestExtraParams`) | `api.js` drops message events whose `isTrusted` is false; ours were never trusted | events from `postMessage` (windows and workers) are trusted |
| 7 | the widget frame's callback ended after 1.25 s ("script ran too long") | third-party frames got half the budget and no extension | they may extend, up to `Page.thirdPartyTaskCapMs` (8 s; same-origin pages 20 s) |

Also: `Function.prototype.toString` of any function defined in a `*-prelude.js` file now reads `function name() { [native code] }` (classes and methods of the new objects would
otherwise print their source); `HTMLIFrameElement`-style `sandbox`/`supports`; the harness `PageRun.lines(hops=)`.

## State now (desktop, live w3.org, this container)
Same request sequence as Chromium up to and including `pat` (401) and `ci`, no `js error` from challenge-platform, the widget renders ("Verifying..." with the Cloudflare
logo, screenshot made with `PROFILE_PNG`). What is left, with evidence:
- **Speed.** The widget frame runs Cloudflare's own bytecode interpreter (a VM inside our VM) for about **40 s** here (log: `slow event: 19529 ms`, then a second long task); Chromium
  needs about 3 s between `ci` and the last `fo`. With the 8 s cap the callback is stopped, `fo` is never sent properly and the page reloads into the challenge again; with a
  120 s cap (`PROFILE_TP_CAP_MS=120000`) the frame finishes, posts `fo`, the parent posts its result and navigates to `/` again, which answers 403 with a new challenge (the response
  is an opaque encrypted blob, so the reason cannot be read; the frame reports `fail` 300010 after the parent's watchdog saw `overrunBegin`). All pages of one tab share **one script
  thread**, so while the frame computes the parent's own timers and `food` acks stall, which is what trips the watchdog. Chromium runs the cross-origin frame in its own process.
  This is interpreter speed (about 13x slower than V8 on this code) plus the single script thread; not a missing API. A real fix is engine speed or a separate thread for
  cross-origin frames: both are big.
- After the compute the frame also logs `Cannot read properties of undefined (reading 'source')`: its own `message` handler gets a message with `data === undefined` (the frame
  `postMessage(undefined, '/')`s to itself while busy). Chromium would hit the same handler; it is not known whether it ignores it. Not changed.
- **No canvas or WebGL was needed** at any point (the challenge never read a canvas, `getContext` or a GL constructor in the paths traced), so no drawing was built.
- Not done: TLS/HTTP2 fingerprint (Conscrypt, HTTP/1.1; see NOTES-google.md), `navigator` objects' constructor names (`navigator.constructor.name` is `Object`, Chrome `Navigator`;
  same for `location`, `history`, `screen`, `performance`, `crypto`), `window.chrome` is undefined although the UA says Chrome 140, `DOMTokenList` instances show constructor `Object`.
  None of these was hit by the challenge in the traces, but fingerprinting scripts read them.

## Tests
`StreamsTest` (shape, queue/reader, backpressure, errors, tee/pipe/iteration, writable/transform, text streams, `Response.body`), `WebRtcShapeTest` (shape, offer + gathering + states,
descriptions/candidates), `IframeTest` additions (window identity in a frame, `sandbox` token list and a script-less frame's window/document and its built-ins after removal, iframe
in a shadow root of a detached tree, trusted message events). Plan `2026-11-27g` has a step "Cloudflare challenge: www.w3.org" (the result depends on the network it runs on).
