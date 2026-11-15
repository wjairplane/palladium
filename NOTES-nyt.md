# nytimes.com render: Chromium comparison and fixes (running notes)

User report (tablet, 1385 CSS px, JS on): no masthead (logo, date, section nav), tiny "SK" at top left, "Today's Paper" overlapping the box border, the lead box has headline but about 700 px of empty space where the lead picture goes, "black and white, no background".

## Method
- Chromium (Playwright, preinstalled) with Palladium's default Android UA, `Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Palladium/0.1 Mobile Safari/537.36` (what the app sends unless "Desktop site" is on; `HttpClient.userAgent`), viewport 1385x764 and 411x800, DSF 1, 6 s settle, JS on and off. Script: `scratchpad/shot.js <url> <w> <h> <out-prefix> [0]` writes `-top.png`, `-full.png` and the serialized DOM.
- Palladium: `LoadProfile` (`PROFILE_PNG`, `PROFILE_DOM`, `SNAP=` record/replay, `PROFILE_PATCH=` to instrument a script by text replacement, `PROFILE_LOG=1`). New: `PALLADIUM_CONSOLE_LINES=n` raises the per-page console cap (50) so instrumented logs are not cut.
- PNG crops: the top 1500 px of the 8000 px `PROFILE_PNG`.

## Finding 1 (root cause of "no masthead, empty lead"): the page's React tree never rendered
Chromium with JS off looks exactly like the user's report (edition links only, "Today's Paper" at the box's corner, headline without picture): the server-rendered HTML has only that skeleton; the masthead logo, date, nav, search/login, the lead video/picture and the rest are rendered by the client (React `hydrateRoot` of `#app`, routes loaded with `React.lazy`). So Palladium with JS on behaved like JS off: hydration never completed.

Trace (patched `main-*.js` and the vendor React chunk with logs): `hydrateRoot` is called; the first render suspends on the home route's `React.lazy(() => __vitePreload(() => import("./chunks/HomeWeb-*.js"), deps))`; React's `pingedLanes` stays 0 forever (root: `pendingLanes` 16, `suspendedLanes` 16, no fibers).
Vite's preload helper inserts a `<link rel=stylesheet>` for each CSS dependency and awaits `load`/`error` on each, then imports. Palladium never fired `load`/`error` on script-inserted links, so the promise never settled.

Fix: `SheetWatcher` (like `ImageWatcher`): a stylesheet link inserted by script (or given its href/rel later) starts the sheet's fetch (shared with layout's `cssFetches`) and gets `load` or `error` as its own task. `Page.requestSheet/sheetState/onSheetSettled`. Test: `LinkLoadEventsTest`.

## Finding 2: `getContext` missing
With the route import going, the next module failed: `lottie-react` does `document.createElement('canvas').getContext('2d').fillRect(...)` while loading. Palladium had no canvas API at all. Added `canvas-prelude.js`: `getContext('2d')` returns a context that draws nothing (all methods, state properties, `getImageData` zeros, `measureText` estimate), `toDataURL`, `toBlob`, `ImageData`, `Path2D`, gradient classes. Other context types return null (so WebGL probes say "unsupported"); `OffscreenCanvas` stays undefined. A shown canvas stays blank (as before). Test: `CanvasStubTest`.

Result: masthead, nav, date and the home route's React tree now render (10k fibers); see "Status" below for what is still different.

## Finding 3: `crypto.subtle` missing
Apollo's persisted queries hash the query text with `crypto.subtle.digest('SHA-256', ...)`; without it every GraphQL request died before it was sent (`ApolloError: Cannot read properties of undefined (reading 'digest')`), the error boundary around the lead column rendered an empty `<div>`, and the SSR'd smartphone list was left in the right rail. Added `crypto.subtle.digest` (SHA-1/256/384/512, Promise of an ArrayBuffer; `__net.digest` in `NetApis`, JS side in `net-prelude.js`). Test: `CryptoSubtleTest`.

## Finding 4: "SK" at the top left
The skip links are `position:absolute; clip:rect(0 0 0 0); width:1px; height:1px; padding:11px 12px` (the legacy "visually hidden" idiom); the engine ignored `clip`, so a 25 px box showed its first letters. Implemented `clip: rect(...)` for absolute/fixed boxes (`Painter.legacyClip`, also in the z-index:auto layer path). Test: `LegacyClipTest`.

## Finding 5: script-built SVG lost its viewBox (masthead logo 184 px wide, then 300x150)
React builds the `<svg>` with `setAttribute('viewBox', ...)`. `Element.setAttribute` kept the case for non-HTML elements but `getAttribute` (and the engine's own `viewbox` lookups) lowercase, so the attribute was never found: the logo box was the 300x150 default. Fixed by lowercasing in `setAttribute` for every namespace (the parser already stores lowercase). Test: `SvgAttributeCaseTest`.
Also: an `<svg viewBox>` with no width/height has a ratio but no size; in normal flow it is as wide as its containing block (CSS 2.1 10.3.2). The engine used the viewBox width (184 px logo in a 485 px link). Fixed in `sizeReplaced` (`ReplacedBox.ratioOnly`), not in shrink-to-fit contexts (float, inline-block, table cell, flex/grid item), where Chromium gives 0 and the engine keeps the viewBox size. Checked against Chromium numerically (block 500x68, in a paragraph 500x500, with margins 460x63, explicit height 368x50). Test: `SvgViewBoxSizeTest`.

## Finding 6: `overflow:hidden` did not clip positioned/transformed descendants of a positioned box
NYT's carousels are `position:relative; overflow:hidden` with transformed slides: the slides spilled out of the right rail. `Painter.collectLayers` dropped the clip of a z-index:auto positioned box (and of a stacking context's own overflow) for the layers inside it. Fixed; test `OverflowClipLayersTest` (8 cases).

## Finding 7: `--x: initial` custom property value
nytimes.com resets `--hp-grid-gap` on every grid cell with `--hp-grid-gap: initial` so nested grids use the fallback in `grid-column-gap: var(--hp-grid-gap, calc(...))`. The engine stored the text "initial" and substituted it (gap 0): every nested grid (lead story: headline column + media) had no gap, the columns overlapped. Now `initial` is the guaranteed-invalid value (var() takes its fallback) and `inherit`/`unset` keep the inherited value. Test: `CustomPropertyKeywordsTest` (includes the nested-grid shape with Chromium's numbers: 283 / 508 wide, second cell at 300).

## Finding 8: `max-width` ignored on column flex items
`flexItemCrossForMeasure` returned the item's width without applying its own `min-width`/`max-width`; NYT's welcome modal (`width:100%; max-width:335px; margin:0 auto` in a column container with `align-items:center`) was 1385 wide and its text ran 715 px across the page. Fixed (and for stretched items). Test: `FlexColumnMaxWidthTest`.

## Status / open items (not fixed)
- **Web fonts** (`@font-face`: nyt-franklin, nyt-cheltenham, nyt-karnak): the engine parses the rules but never loads a font, so all text uses the platform's fallback (a wide serif for headlines, sans for UI). NYT serves woff2: needs a Brotli decoder plus woff2 table reconstruction and a Typeface per face on Android (`Typeface.createFromFile` takes ttf/otf only). Estimate 3-5 days. Biggest remaining visual difference (line breaks and widths differ everywhere).
- **Lead video** (`nyt-betamax`, custom element + shadow DOM): the engine has no media playback, so the player shows its "Unable to play video" overlay on a dark box where Chromium shows the poster frame/video. The poster is an image inside the shadow tree; showing it needs the player to skip the error state (it listens to the `<video>` error event) - not investigated further. Small if only the poster is wanted (unknown), large for real playback.
- Shrink-to-fit contexts (float, inline-block, table cell) with a viewBox-only `<svg>`: Chromium gives 0x0, the engine keeps the viewBox size.
- Hydration of the whole page takes 25-30 s of script time on this machine (360 module files, 50k styled elements); a phone will be slower. Lower stories show gray skeleton blocks until their lazy chunks have run.
- Parser-inserted `<link rel=preload as=style onload="this.rel='stylesheet'">` (loadCSS pattern) still gets no `load` event (only script-inserted stylesheet links do).
- MDN vs Chromium (1385 px, top 1500 px): see the report; only differences are fonts (Inter/system fallback vs Chromium's), the third-party ad slots (live ads) and the search box; nothing trivial left.

## Replay fidelity
- `Snapshot` (desktop replay) now answers every CORS preflight (`OPTIONS`) itself: responses were keyed by URL only, so a recorded preflight and its GET shared one entry and replayed GraphQL requests failed with `CORS preflight failed`.
- Replays and live loads need 25-30 s before the whole page has hydrated on this machine (script thread time); the PNG must be taken late (`LoadProfile <url> 1385 30`).
