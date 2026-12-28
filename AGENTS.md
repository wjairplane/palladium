# AGENTS.md

Instructions for every coding agent working on this repository (Claude Code reads them through `CLAUDE.md`, which imports this file; Codex reads this file directly). Keep one copy: edit this file, never `CLAUDE.md`.

Palladium is an Android web browser with its **own engine written from scratch in Kotlin** (HTML, CSS, layout, paint, a JavaScript parser and bytecode VM, networking, media). Not Chromium, Gecko, WebKit or WebView. Repository: `wjairplane/palladium` (public, Apache 2.0). Start with `README.md`, then the `NOTES-*.md` file for the area you work on: each one holds that area's findings, measurements and decisions.

## How the developer works (standing rules)

- **Delegate all coding.** The main agent must never write or edit code directly. Claude Code sessions must delegate all coding to subagents using the latest available Sonnet model with medium effort. Codex sessions must delegate all coding to subagents using the latest available ChatGPT Sol model with medium reasoning effort. If the required model is unavailable for the session, report the limitation before using an alternative. The main agent plans the work, coordinates subagents, reviews their changes, runs tests, and delivers builds.
- **One branch per tool and session.** Claude Code and Codex never commit to the same branch at the same time: each works on its own branch (Claude Code: `claude/...`, Codex: `codex/...`) and changes reach `main` through pull requests. Before starting, fetch `main` and branch from it (or merge it in), so work isn't based on stale code.
- **Commit and push finished work without asking**, only to your own working branch. Never force-push. Never commit another agent's unfinished work. Don't open or merge pull requests unless asked.
- **Commit messages:** English, short subject, a body when useful, and each tool signs only as itself: Claude Code ends with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` (adjust the model name to the one actually used); Codex uses its own trailer or none. **No session links in commits** (no `Claude-Session:` line or similar; the developer had them removed from history).
- **Send links, not files**, for builds and reports, unless the developer asks for the file itself.
- **Ask first** before: adding Canvas 2D or WebGL, HTTP/2 (both the developer's decision), new libraries, or anything that changes user data or privacy.
- **Never enter real credentials** anywhere (tests, the emulator, the self-test).
- The developer works on **Windows** and **can't use Android Studio** there: every build they install comes from CI. They test on a **Samsung Galaxy S24 (SM-S926N)** phone and a slower **Galaxy Tab S7 FE (SM-T733)** tablet.
- The developer declined a cloud-environment setup script: don't propose environment changes again.
- Self-test advice: run it **not signed in to Google**; if they ever must sign in, use a spare account and clear storage afterwards before sending a zip.

## Layout

- `engine/`: the engine (pure Kotlin/JVM, compiled with `-Xjdk-release=17`). JS VM: keep `VM.loop` under 8000 bytes (`VmMethodSizeTest`; about 7.7 KB now) or HotSpot/ART stop compiling it.
- `app/`: the Android shell, `app.palladium.browser`, minSdk 26, targetSdk 35. UI in `Ui.kt`, `UiLogic.kt`, `Screens.kt`, `MainActivity.kt`; Inter font in `assets/fonts/`.
- `desktop/`: desktop harness for running pages and profiling in the container.
- `scripts/`: emulator scripts (`scripts/emulator/`, `emulator-selftest.sh`), icon generator (`scripts/icon/`).
- Build types: `debug`, `preview` (debug with the debugger off) and `release` (R8 minify + shrinkResources, about 1 MB). `BuildConfig.DEV_TOOLS` is true for debug and preview, false for release; it gates Settings › Debug, logging, the diagnostics log, the profiler, the watchdog and the adb extras (`timescale`, `selftest_plan`, `ui_open`).

## Builds and releases

- **CI** (`.github/workflows/build.yml`) runs on every push and PR: tests, then publishes `palladium-preview-<7-char commit>.apk` to the rolling **`preview-builds`** pre-release (keeps 5; the workflow moves the tag to the pushed commit). Link: `https://github.com/wjairplane/palladium/releases/download/preview-builds/palladium-preview-<commit>.apk`. Preview builds are debug-signed: they install over each other but not over the release APK.
- **Release** (`.github/workflows/release.yml`, workflow_dispatch, input `version_name`): builds and signs the APK, verifies it with apksigner, creates release `v<version>` with the APK, the mapping file and SHA-256s in the notes. Start it with `gh api -X POST repos/wjairplane/palladium/actions/workflows/release.yml/dispatches -f ref=main -f inputs[version_name]=X.Y.Z`. Signing secrets: `PALLADIUM_KEYSTORE_BASE64`, `PALLADIUM_KEYSTORE_PASSWORD`, `PALLADIUM_KEY_ALIAS` (certificate CN=wjairplane, RSA 4096). Latest release: **v0.2.0**. Never commit a keystore.
- Claude Code cloud sessions: only `gh api` (REST) works. Allowed: push branches, open/merge PRs (when asked), read runs and logs, dispatch workflows, download release assets via `repos/.../releases/assets/<id>` with `Accept: application/octet-stream`. Refused: deleting branches, pushing tags, reading secrets.
- Known CI flakes: Maven 429s, and occasionally `TapTest`, `PageRetireTest`, `MediaScriptTest`, `RecursionDepthTest`.
- The Android Gradle plugin may not resolve in a fresh container; then `:app` compiles only in CI. `:engine` tests run locally with `./gradlew :engine:test`.

## Self-test (how device results come back)

The app has a built-in self-test: ⋮ → Settings → Debug → Self-test (preview builds only). It walks `app/src/main/assets/selftest/plan.json` and writes a zip with `report.txt` and screenshots, which the developer sends back. The current 20 steps cover browsing, navigation, media playback, iframe controls and two runs of the offline memory fixture.

- Before building each preview, including UI-only previews, update the embedded self-test plan. Bump its `version` (date + letter, e.g. `2026-12-28b`), prepend the build changes and checks to `buildNote`, then retain the old note after "EARLIER NOTES OF THIS PLAN: ". Keep the baseline steps and their order comparable. Update the relevant step `check` text with expected results and regressions to look for, and add targeted automated actions or screenshots where the runner supports them. Record any checks that need human review in the embedded plan.
- `report.txt`: a SUMMARY table (load ms, scripts ms, JS errors, GCs, heap), then per step the check text, actions, `action: final page: <url> | title: <title>`, flagged lines, the `load:`/`profile:` lines, then the full log (`net:` lines for Google, YouTube and Cloudflare hosts with cookie **names** only, `media:`, `workers:`, `js error` lines).
- The emulator in a cloud container (API 30, see `NOTES-emulator.md`) can run the self-test too; any agent may start it any time without asking.

## Where things stand (December 16, 2026)

- **Last phone run** (S24, build 12f3a47, plan 2026-12-10a): 18/18 steps loaded; YouTube's player is accepted (HTTP 200, playabilityStatus OK) and plays with hardware decoders; Google search returns results (no "unusual traffic"). The developer confirmed YouTube plays on youtube.com (sound untested).
- **Interpreter speed work** (Dec 2026, see `NOTES-js-perf-study.md`): literal and constant folding, switch jump tables, superinstructions, frame pool. Cloudflare challenge replay 44.8 s → 30.4 s on the desktop (about 1.47x); ordinary pages unchanged. test262: 40723 passes (pinned commit 4db99ac4), no regressions.
- **Cloudflare** (`NOTES-cloudflare.md`): the Turnstile widget runs an obfuscated VM (about 3 billion ops). On the S24 the compute now **finishes** (about 17 s, no "ran too long") and the page reloads after posting its answer; whether Cloudflare accepts it is still unknown. On the slower tablet one callback exceeds the 8 s cap for third-party frames and the check never completes. Raising the cap doesn't help: all frames share one script thread, so the parent's own watchdog fails the check.
- **Plan 2026-12-16a** (build **a75c939**, the newest preview): the Cloudflare step waits 45 s and logs the challenge's requests (`net:` lines for `www.w3.org` and `challenges.cloudflare.com`, cookie names only) plus the final URL and title. The tablet run of it showed the 8 s cut and "Just a moment..." at the end; 0 script errors on all steps.

## Open items / next steps

1. **Waiting for the developer's S24 self-test zip of build a75c939** (plan 2026-12-16a). Check in the Cloudflare step: the status of each POST to `/cdn-cgi/challenge-platform/`, whether `cf_clearance` is set, every top-level navigation (403 with a new challenge vs 200 W3C home page), the final page title, and how long each "Verifying..." lasts.
2. **JIT decision** depends on that result. Reaching about 15 s on slower phones needs roughly 4-11x; interpreter work tops out around 2-3x, so only a JIT (generating dex on ART, 2-3 months with risk) gets there, and Cloudflare may still refuse us for other reasons (fingerprint, IP, TLS). Agreed order if the developer continues: measure the phone factor first, then a one-day ART dex feasibility test. A cheaper partial step is running cross-origin frames on their own script thread (1-2 weeks; stops the parent's watchdog stalling but doesn't speed the compute).
3. **Unanswered proposal:** give the preview build an applicationId suffix `.preview` so preview and release install side by side (optionally number preview builds).
4. Media download speed: no client slowness found on the desktop; the developer was asked to compare with Chrome on the phone.
