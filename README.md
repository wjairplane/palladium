# Palladium

A web browser for Android built on its **own engine, written from scratch in Kotlin**. It doesn't use Chromium, Gecko, WebKit or Android's WebView.

## Engine (`engine/`, pure Kotlin/JVM)

| Area | What's implemented |
|---|---|
| HTML | Spec-style tokenizer (character references, raw text/RCDATA), tree builder with implied tags, auto-closing, adoption agency for misnested formatting, table foster parenting, SVG/MathML foreign content, quirks mode |
| CSS | Parser (`@media`, `@supports`, `@import`, `@font-face`, `@keyframes`, `@layer`), Selectors Level 4 subset (`:is/:where/:not/:has/:nth-*`, attribute operators, combinators, pseudo-elements), cascade with origins/specificity/`!important`, inheritance, custom properties and `var()`, `calc()/min()/max()/clamp()`, logical properties, shorthands, colors (hex, rgb, hsl, hwb, lab, lch, oklab, oklch, color-mix), media queries including range syntax |
| Layout | Block formatting contexts with margin collapsing, inline formatting (line breaking, white-space modes, vertical-align, text-align/justify, text-indent, basic bidi), floats and clearance, relative/absolute/fixed/sticky positioning, flexbox, grid (tracks, `fr`, `minmax`, `repeat(auto-fill/auto-fit)`, named areas, auto-placement), tables (auto/fixed layout, colspan/rowspan, separate/collapsed borders, captions), lists and counters, generated content, replaced elements, form controls |
| Paint | Stacking contexts and z-order, backgrounds (images, linear/radial/conic gradients, size/position/repeat), borders with radii and styles, box/text shadows, opacity, 2D transforms, filters, `clip-path`, CSS masks, overflow clipping and scrolling, SVG renderer (paths, shapes, gradients, `use`/`symbol`, transforms, text) |
| Network | HTTP(S) with redirects, gzip, cookies, caching, charset sniffing, `data:` URLs |
| Browser | Tabs, history, link/form navigation (GET/POST, multipart), fragment navigation, hit testing |

## Android app (`app/`)

Canvas rendering backend, smooth scrolling/fling, pinch and double-tap zoom, URL/search bar, tabs (including private tabs), bookmarks, history, find in page, downloads, share, long-press link and image menus, form input editing, desktop-site mode, dark pages, persistent cookies.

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

JavaScript is experimental and off by default. Turn it on from the menu (JavaScript). The engine is written from scratch (bytecode VM, Promises, Proxy, typed arrays, Intl) with DOM, events, timers, fetch/XMLHttpRequest and cookies. Known gaps: timers run on a short virtual clock, scripts get no layout geometry, `matchMedia` is always false, and a runaway script can't be interrupted.
