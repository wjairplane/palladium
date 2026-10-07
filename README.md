# Palladium

A non-Chromium browser for Windows, built on Mozilla's **Gecko** engine. Palladium is a
distribution of the official Firefox binaries plus a config layer: it is not a from-source
Gecko build. Tabs, omnibox, back/forward/reload, bookmarks, history, downloads and
find-in-page (Ctrl+F) are all provided by Gecko.

## What Palladium adds
- `distribution/policies.json`: no telemetry/studies/Pocket, DuckDuckGo default, strict
  tracking protection, third-party cookies blocked, uBlock Origin preinstalled.
- `palladium.cfg` + `defaults/pref/autoconfig.js`: default prefs; seeds the theme into the profile.
- `chrome/`: userChrome/userContent theme.
- `installer/palladium.nsi`: Windows installer (per-user, Start Menu + Desktop shortcuts, own profile).

## Build
Windows installer (built by CI on `windows-latest`, see `.github/workflows/build.yml`):

    scripts/build.sh win64        # needs bash and 7z
    makensis installer/palladium.nsi   # -> dist/Palladium-Setup.exe

Linux test build: `scripts/build.sh linux64` then `dist/linux64/firefox`.

## Status
Linux overlay verified (policies active in `about:policies`, theme copied to profile). The
Windows installer path is built by CI and has not been run locally.

Firefox and the Firefox logo are Mozilla trademarks; rebrand before public redistribution.
Licensed MPL 2.0 (config files here are yours to relicense).

## Android

`android/` is a GeckoView (Gecko) app with tabs, omnibox, bookmarks, history, downloads and find-in-page.
Build: `cd android && ./gradlew assembleDebug` (needs the Android SDK). **Not yet built or run**: the
first attempt hit a Maven Central rate limit (HTTP 429), so the code is uncompiled and may need fixes.
