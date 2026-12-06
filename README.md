# Palladium

Palladium is a web browser for Android with its **own engine, written from scratch in Kotlin**. It is not Chromium, Gecko, WebKit or Android's WebView: every step from reading a page's HTML to drawing it on the screen is code in this repository.

- **HTML**: spec-style tokenizer and tree builder, SVG and MathML content.
- **CSS**: cascade, selectors, flexbox, grid, tables, floats, custom properties, `@font-face` web fonts (WOFF, WOFF2 and a pure-Kotlin Brotli decoder).
- **Layout and painting**: block, inline, flex, grid and table layout; stacking contexts, gradients, transforms, filters, an SVG renderer.
- **JavaScript** (experimental): a parser and a bytecode VM written for this project, with a DOM, events, `fetch`, modules, workers and iframes.
- **Networking**: HTTP/1.1 with keep-alive, redirects, cookies and an HTTP cache.
- **Media**: `<video>` and `<audio>` decoded with Android's MediaCodec, plus Media Source Extensions.

The Android app (`app/`) is a thin shell around the engine: it draws the engine's output on a canvas and adds the browser UI.

## Screenshots

<table>
  <tr>
    <td><img src="docs/screenshots/wikipedia.jpg" width="200" alt="A Wikipedia article"></td>
    <td><img src="docs/screenshots/hacker-news.jpg" width="200" alt="Hacker News"></td>
    <td><img src="docs/screenshots/tabs.jpg" width="200" alt="The tab switcher"></td>
    <td><img src="docs/screenshots/menu.jpg" width="200" alt="The menu"></td>
    <td><img src="docs/screenshots/private-tab.jpg" width="200" alt="A private tab in the dark theme"></td>
  </tr>
  <tr align="center">
    <td>Wikipedia</td><td>Hacker News</td><td>Tabs</td><td>Menu</td><td>Private tab</td>
  </tr>
</table>

## Install

1. Open the [Releases page](https://github.com/wjairplane/palladium/releases) on your phone and download the signed APK of the latest release, `palladium-<version>.apk`. The release notes list its SHA-256.
2. Open the file. Android will ask you to allow installs from your browser or file manager ("install unknown apps"); allow it for that app.
3. Palladium needs **Android 8.0 or newer**.

Testers can also take the rolling [`preview-builds`](https://github.com/wjairplane/palladium/releases/tag/preview-builds) pre-release: CI attaches an APK for each push (`palladium-preview-<commit>.apk`). These are debug-signed test builds, not releases: they install as a separate signature from the release APK, so uninstall one before installing the other.

**Check your download** (compare with the SHA-256 in the release notes):

```
certutil -hashfile palladium-<version>.apk SHA256     # Windows
sha256sum palladium-<version>.apk                      # Linux
shasum -a 256 palladium-<version>.apk                  # macOS
```

## What works

- **Browsing**: tabs, private tabs (no history, cookies or site data kept), bookmarks, history, downloads, find in page, view source, share, long-press menus for links and images, form input, pinch and double-tap zoom, desktop-site mode, dark pages, a new tab page with shortcuts.
- **Search engines**: DuckDuckGo (HTML and Lite), Google, Bing, Wikipedia and Startpage.
- **Page rendering**: ordinary content sites such as Wikipedia, Hacker News, DuckDuckGo's HTML search and news sites render, with web fonts, images (`srcset`, `<picture>`), SVG, flexbox and grid.
- **JavaScript** (experimental, **off by default**; menu, then JavaScript): ES2015+ language features, Promises, Proxy, typed arrays, Intl, modules, custom elements, shadow DOM, web workers, iframes, `fetch` and `XMLHttpRequest`. On the [test262](https://github.com/tc39/test262) suite (pinned commit `4db99ac4`) the engine passes **40,726 of 42,020 tests, 96.9%**. That number covers the tests that are run: 11,781 of 53,801 are skipped, among them `intl402/`, Temporal, ShadowRealm, Atomics and SharedArrayBuffer, decorators and a few proposals (see `NOTES-test262.md`). It is a language-conformance score, not a measure of how many websites work.
- **Audio and video**: `<video>`, `<audio>` and Media Source Extensions play what the device's MediaCodec can decode, with native controls.

## Known limits

- **JavaScript is slow.** It is an interpreter with no JIT, so script-heavy sites load slowly, and some (including anti-bot checks such as Cloudflare's challenge) can time out or fail. That is why it is off by default.
- **No canvas drawing or WebGL.** `getContext('2d')` exists so scripts keep running, but nothing is drawn; WebGL is not available.
- **HTTP/1.1 only** (no HTTP/2 or HTTP/3), through the platform's `HttpURLConnection`.
- **No DRM (EME)**; encrypted streams do not play. Fullscreen video and subtitles are not implemented.
- **YouTube video does not play yet.** Its player loads but does not get as far as playing a video.
- Memory is limited: very large pages are cut off or dropped to protect the app from running out of memory.
- Some sites block unusual browsers or break in ways nobody has looked at yet. Expect rough edges; this is a young engine.

## Build from source

You need JDK 17 and the Android SDK (set `sdk.dir` in `local.properties` or `ANDROID_HOME`). On Windows use `gradlew.bat` instead of `./gradlew`.

```
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assemblePreview    # app/build/outputs/apk/preview/app-preview.apk
./gradlew :app:assembleRelease    # app/build/outputs/apk/release/app-release.apk
./gradlew :engine:test            # engine unit tests
./gradlew :app:testDebugUnitTest  # app unit tests
```

- **Preview** is the debug build without the debuggable flag. Android runs a debuggable app with limited optimization, so judge speed and smoothness with the preview APK, not the debug one. It keeps the debug tools.
- **Release** is minified (R8) and has the developer tools off. It is unsigned unless `PALLADIUM_KEYSTORE_FILE`, `PALLADIUM_KEYSTORE_PASSWORD` and `PALLADIUM_KEY_ALIAS` are set. `-PversionName=` and `-PversionCode=` set the version.

**Desktop runner.** `desktop/` renders a page to a PNG with a Java2D backend, which is handy for checking the engine on real sites without a phone:

```
./gradlew :desktop:installDist
desktop/build/install/desktop/bin/desktop https://news.ycombinator.com out.png 412
```

**test262.** Clone [tc39/test262](https://github.com/tc39/test262) at the commit in `desktop/test262/COMMIT`, then run `desktop/scripts/test262.sh --root <path-to-test262> [--jobs 4] [path-prefix ...]`. `NOTES-test262.md` has the details. CI runs a one-in-ten sample and fails on regressions.

**Releases (maintainers).** In GitHub, Actions, **release**, Run workflow, enter a version name such as `0.2.0`. The workflow builds the signed release APK (version code is the run number), checks the signature and publishes a GitHub Release with the APK and its SHA-256. It needs the repository secrets `PALLADIUM_KEYSTORE_BASE64`, `PALLADIUM_KEYSTORE_PASSWORD` and `PALLADIUM_KEY_ALIAS`. Never commit a keystore.

## Project layout

- `engine/`: the engine, pure Kotlin/JVM with no Android dependency (HTML, CSS, layout, paint, JavaScript, networking, media, fonts) and its tests.
- `app/`: the Android app (browser UI, canvas backend, MediaCodec glue, settings).
- `desktop/`: the desktop runner, profiling harnesses and the test262 runner.
- `scripts/`: emulator and icon scripts.
- `NOTES-*.md`: design notes and measurements for individual areas (fonts, media, workers, iframes, memory, JavaScript speed, test262).

## License

Palladium is licensed under the [Apache License 2.0](LICENSE).

Third-party material:

- **Inter** (interface font, `app/src/main/assets/fonts/InterVariable.ttf`): SIL Open Font License 1.1, see `app/src/main/assets/licences/Inter-OFL.txt`. Subsets of Inter are also used as test fonts in `engine/src/test/resources/fonts/`.
- **Brotli static dictionary** (`engine/src/main/resources/app/palladium/engine/font/brotli-dictionary.bin`, as specified in RFC 7932) and the tables derived from it: generated from the MIT-licensed [google/brotli](https://github.com/google/brotli) sources. The decoder itself is original Kotlin.
- **DejaVu fonts**: small subsets of DejaVu (`dejavu-*` in `engine/src/test/resources/fonts/`) are used only as test inputs for the font decoders and are not part of the app. DejaVu is based on Bitstream Vera and is distributed under the free DejaVu/Bitstream Vera license (permission to use, copy, modify and distribute, with the fonts' copyright notice, https://dejavu-fonts.github.io/License.html).
