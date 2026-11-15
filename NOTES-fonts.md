# Web fonts (@font-face): running notes

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, committed at every step.

## Status
- Nothing built yet (read the code; design below). Next: step 1 (CSS @font-face parsing + matching in `engine/.../font/`).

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
