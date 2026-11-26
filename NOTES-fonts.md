# Web fonts (@font-face): running notes

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, committed at every step.

## Status
- Step 1 done: `FontFaceDef` (all descriptors, src hints, unicode-range), `FontMatcher` (CSS Fonts 4 matching), `FontSpec` now carries `stretch` and `variations` (`font-variation-settings` is an inherited property). Tests `FontFaceCssTest`. Engine suite 557 green.
- Step 3 done (formats): `Brotli` (pure Kotlin RFC 7932; dictionary `engine/src/main/resources/.../brotli-dictionary.bin` and `BrotliTables.kt` generated from the MIT-licensed google/brotli 1.2.1 sources: `c/common/dictionary_inc.h`, `transform.c`, `context.c`), `Woff`, `Woff2` (glyf/loca/hmtx transforms, written like the reference decoder), `Sfnt` (validation like OTS in miniature, cmap coverage, fvar axes, name), `SfntWriter`, `FontFormats.toSfnt/load`.
  Verified: 173 Node brotli vectors (BROTLI_VECTORS=dir), 71 real Google Fonts woff2 (Roboto, Open Sans, Noto JP/KR/Arabic/Emoji, Material Icons...) are byte-identical to Google's reference decoder (wawoff2, the emscripten build) (FONT_CORPUS=dir; tests `BrotliTest`, `FontFormatsTest`), plus truncation/corruption fuzz. Test corpus generation: scratchpad scripts (fontTools subsets, wawoff2 compress/decompress), not committed.
- Steps 2, 4, 5 done (engine + desktop; Android uncompiled): `WebFontSet` (per page; faces from the style pass via `StyleAware`/`Pipeline`, lazy download per face when layout needs a code point in its unicode-range, limits: 32 files, 40 MB downloaded, 64 MB registered), `WebFontMeasurer` + `FontRunGfx` (split runs per font), `WebFontKey` (family key handed to the platform), `TextMeasurer.registerFont/unregisterFont/hasLocalFont`. `Page` owns the set (`fontSet`, `measurer`), fetches through HttpClient/HttpCache with a CORS check for cross-origin fonts (Origin sent, no cookies, ACAO enforced; no preflight), batches arrivals into one `dirty`+`onInvalidate` (waits until no face is still loading, polling every 40 ms, at most 250 ms after the first arrival, so the result does not depend on the gaps between fonts), staleness via `loadVersion`, `shutdown()` unregisters. Desktop: `AwtFonts.registerWeb` (Font.createFont). Android: `AndroidMeasurer.registerFont` (temp file + `Typeface.Builder`, variation settings, fake bold/italic on the Paint). Tests `WebFontPageTest` (7). Engine suite 574 green.
- Step 6 done: `FontApis` (`document.fonts`: ready/status/load/check/add/delete/clear/has/size/iteration/forEach, `loading`/`loadingdone`/`loadingerror` events; `FontFace`: family, style, weight, stretch, unicodeRange, display, variationSettings, variant/featureSettings, status, loaded, load(); source as `src` string, ArrayBuffer, typed array or DataView). `Page.syncFontRules()` lets scripts see declared faces before any layout; the script-layout cache is keyed by `fontSet.loadVersion`. Tests `FontApiTest` (6). Engine suite 580 green.
- Harness: `LoadProfile` has `PROFILE_FONTS=0` (control: no web fonts), `PROFILE_EVAL` now runs on the script thread (`Page.evalHarness`; it had silently stopped working), a `FONTS requested=...` line and waits for fonts and their relayouts; `Render` waits for fonts (`PALLADIUM_FONTS=0` control); `MemSoak` has `SOAK_FONTS=0`. Scripts used for the Chromium comparison are not committed (scratchpad `fonts/`: shot.js, measure.js, run-pal.sh, compare.py).
- Next: Chromium comparison table, costs, MemSoak, README (README done).

## Design
- Pure-JVM `engine/.../font/`: `FontFaceDef` (parsed descriptors), `FontMatcher` (CSS Fonts matching: family list, weight/style/stretch, unicode-range per code point),
  `Sfnt` (table directory, cmap coverage, name, fvar), `Woff`, `Woff2`, `Brotli` (pure Kotlin; static dictionary as a resource generated from the MIT-licensed Brotli sources), `WebFontSet` (per page: faces, loading, relayout hook).
- Layout and painting keep using `FontSpec`. A per-page `WebFontMeasurer` (wraps the platform measurer) and a `FontRunGfx` (wraps the Gfx) split a text run by face and hand the
  platform a `FontSpec` whose first family is a key `"\u0000web:<id>|..."` (`WebFontKey`: face id, variation axes, synthetic bold/italic). Platform measure caches are therefore keyed by the real font.
- Platform hook on `TextMeasurer`: `registerFont(id, sfnt)`, `unregisterFont(id)`, `hasLocalFont(name)` (defaults: no). Desktop: `Font.createFont`. Android: `Typeface.Builder(File)` (API 26 = minSdk).
- Page owns the set; bytes come through `HttpClient`/`HttpCache`; page shutdown unregisters the fonts. Nothing static refers to a page.
- font-display: swap behaviour for every value (fallback first, relayout on arrival).

## Known gaps (kept current)
- (none recorded yet)
