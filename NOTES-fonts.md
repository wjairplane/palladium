# Web fonts (@font-face): running notes

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, committed at every step.

## Status
- Step 1 done: `FontFaceDef` (all descriptors, src hints, unicode-range), `FontMatcher` (CSS Fonts 4 matching), `FontSpec` now carries `stretch` and `variations` (`font-variation-settings` is an inherited property). Tests `FontFaceCssTest`. Engine suite 557 green.
- Step 3 done (formats): `Brotli` (pure Kotlin RFC 7932; dictionary `engine/src/main/resources/.../brotli-dictionary.bin` and `BrotliTables.kt` generated from the MIT-licensed google/brotli 1.2.1 sources: `c/common/dictionary_inc.h`, `transform.c`, `context.c`), `Woff`, `Woff2` (glyf/loca/hmtx transforms, written like the reference decoder), `Sfnt` (validation like OTS in miniature, cmap coverage, fvar axes, name), `SfntWriter`, `FontFormats.toSfnt/load`.
  Verified: 173 Node brotli vectors (BROTLI_VECTORS=dir), 71 real Google Fonts woff2 (Roboto, Open Sans, Noto JP/KR/Arabic/Emoji, Material Icons...) are byte-identical to Google's reference decoder (wawoff2, the emscripten build) (FONT_CORPUS=dir; tests `BrotliTest`, `FontFormatsTest`), plus truncation/corruption fuzz. Test corpus generation: scratchpad scripts (fontTools subsets, wawoff2 compress/decompress), not committed.
- Next: loading + platform + relayout (steps 2, 4, 5); then script API (6); then Chromium comparison and costs.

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
