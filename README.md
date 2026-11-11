# Palladium

A web browser for Android built on its **own engine, written from scratch in Kotlin**. It doesn't use Chromium, Gecko, WebKit or Android's WebView.

## Engine (`engine/`, pure Kotlin/JVM)

| Area | What's implemented |
|---|---|
| HTML | Spec-style tokenizer (character references, raw text/RCDATA), tree builder with implied tags, auto-closing, adoption agency for misnested formatting, table foster parenting, SVG/MathML foreign content, quirks mode |
| CSS | Parser (`@media`, `@supports`, `@import`, `@font-face`, `@keyframes`, `@layer`), Selectors Level 4 subset (`:is/:where/:not/:has/:nth-*`, attribute operators, combinators, pseudo-elements), cascade with origins/specificity/`!important`, inheritance, custom properties and `var()`, `calc()/min()/max()/clamp()`, logical properties, shorthands, colors (hex, rgb, hsl, hwb, lab, lch, oklab, oklch, color-mix), media queries including range syntax (strictly validated; device, pixel-ratio and scripting features) |
| Layout | Block formatting contexts with margin collapsing, inline formatting (line breaking, white-space modes, vertical-align, text-align/justify, text-indent, basic bidi), floats and clearance, relative/absolute/fixed/sticky positioning, flexbox, grid (tracks, `fr`, `minmax`, `repeat(auto-fill/auto-fit)`, named areas, auto-placement), tables (auto/fixed layout, colspan/rowspan, separate/collapsed borders, captions), lists and counters, generated content, replaced elements, form controls |
| Paint | Stacking contexts and z-order, backgrounds (images, linear/radial/conic gradients, size/position/repeat), borders with radii and styles, box/text shadows, opacity, 2D transforms, filters, `clip-path`, CSS masks, overflow clipping and scrolling, SVG renderer (paths, shapes, gradients, `use`/`symbol`, transforms, text) |
| Network | HTTP/1.1 over the platform's HttpURLConnection: kept-alive connections (up to 16 idle), 10 parallel downloads per page, redirects, gzip/deflate, cookies, charset sniffing, `data:` URLs; concurrent GETs of one URL share one response; an HTTP cache for images, stylesheets, scripts and fonts that follows Cache-Control/Expires and revalidates with ETag/Last-Modified, in memory (24 MB) and, in the app, on disk in its private cache directory (64 MB, kept across restarts; never for private tabs or `no-store`) |
| Browser | Tabs, history, link/form navigation (GET/POST, multipart), fragment navigation, hit testing |
| JavaScript (experimental) | Own bytecode VM (Promises, Proxy, typed arrays, Intl), DOM and events, fetch/XMLHttpRequest, cookies; timers on a deterministic virtual clock in a bare `Page` and in real time in tabs (paused in background tabs); layout geometry for scripts (`getBoundingClientRect`, `offset*`/`client*`/`scroll*`, `getComputedStyle`, `elementFromPoint`, scrolling), `matchMedia` with `change` events, IntersectionObserver, ResizeObserver, `scroll`/`resize` events; every script, callback and native loop runs under a time budget and can be stopped |

## Android app (`app/`)

Canvas rendering backend, smooth scrolling/fling, pinch and double-tap zoom, URL/search bar, tabs (including private tabs), bookmarks, history, find in page, downloads, share, long-press link and image menus, form input editing, desktop-site mode, dark pages, persistent cookies. Settings → Diagnostics log shows the engine's log; it is also kept in a file in the app's private storage, so the lines from a session that was killed (after "not responding") appear at the next start, and a watchdog logs the UI thread's stack when it stalls for 2 s.

## Desktop tool (`desktop/`)

A Java2D backend for rendering pages to PNG, used to check the engine against real sites:

```
./gradlew :desktop:installDist
desktop/build/install/desktop/bin/desktop https://news.ycombinator.com out.png 412
```

## Building

```
./gradlew :engine:test          # engine unit tests
./gradlew :app:assembleDebug    # APK at app/build/outputs/apk/debug/app-debug.apk
```

CI builds the APK on every push and uploads it as an artifact.

## Status

JavaScript is experimental and off by default. Turn it on from the menu (JavaScript). The engine is written from scratch (bytecode VM, Promises, Proxy, typed arrays, Intl) with DOM, events, fetch/XMLHttpRequest and cookies. In a tab, timers and `requestAnimationFrame` run in real time on one script thread and pause while the tab is hidden; scripts can measure the page (forced layout), use `matchMedia`, IntersectionObserver and ResizeObserver, and get `scroll` and `resize` events. Scripts that scripts insert run (inline at insertion; external ones fetched in parallel, async or in order, with `load`/`error`), `defer` scripts run after the others, and `document.write` from a parser script works. `history` (pushState/replaceState, popstate on back/forward within a page) and `location` (assigning navigates, setting the hash fires `hashchange`) are wired to the tab. Errors are logged with file:line:col and a short stack (also in `Error.stack`, `window.onerror` and `unhandledrejection`), each load logs a `scripts:` summary line and a `load:` line (net, parse, styles, scripts with their forced layouts, images, layout), and load scripts over 200 ms are named; the app also logs `paint: first content` (the first frame with text or images, timed from the start of the load). A page is shown once it is parsed and styled and its render-blocking scripts (classic scripts in `<head>`, at most 1 s) have run, while its other scripts still run; images download alongside stylesheets and scripts, and a page waits for none of them to be shown (they appear as they arrive); changes that cannot affect rendering (detached nodes, scripts added to `<head>`, unstyled classes and `data-*`/`aria-*` attributes) force no layout. A runaway script is stopped by its time budget, and the menu's "Stop page scripts" stops a page's timers. Known gaps: no ES modules (`type=module` is skipped; `nomodule` fallbacks run), MutationObserver, canvas drawing or a real CSSOM (`insertRule` only edits `<style>` text); stylesheets and images added by scripts after load are not fetched and get no `load` event; synchronous XMLHttpRequest blocks the script thread (fetch and async XHR don't); `history` state is copied as JSON; a tap that arrives while a long script callback is running skips the page's click handlers (a tap never waits on the UI thread: the page's handlers get it if the script thread takes it within 0.3 s and answer within 1 s, then the default action follows); a page that allocates huge arrays has its scripts stopped rather than getting a RangeError; every forced layout restyles and relays out the whole document (about 30-60 ms on a desktop JVM for mobile Wikipedia's Cat article, roughly ten times that on a phone), and React's work on bbc.com/news still exceeds the callback budget. Scripts of 4 KB or more are compiled once per session and shared between pages.
