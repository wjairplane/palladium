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
