# Testing on the Android emulator (no hardware acceleration)

Branch `claude/vibrant-pascal-rjo805`. Hand-over file. Written in the session that first got an emulator running in the agent container (Linux, 4 cores,
about 15 GB RAM, no KVM). Everything here was done there; paths use `$HOME/android-sdk`.

## What the emulator can and cannot tell us

* **Can**: crashes, ANRs, exceptions in the Android-only code (`app/`: `CodecPlayer`, `AndroidMedia`, `PageView`, text editor overlay, the self-test),
  whether media starts at all (software decoders `c2.android.*` and `OMX.android.goldfish.h264.decoder`), event order, forms and taps through the real
  `PageView` hit testing, iframes, workers, heap growth over a sequence of pages, the log lines the phone run also produces.
* **Cannot**: speed or smoothness (it runs 10-20x slower than the phone: a 6 s video clip took 9 s to show its first frame, `layout` of a small page 0.6-3 s),
  anything that needs a real network or real sites unless you set up the proxy and CA as in "Testing the release build" below (Google, YouTube and Cloudflare flag the datacenter address; Wikipedia rate-limits it after a few loads, HTTP 429),
  hardware decoders, HEVC/VP9/AV1 availability, audio output (there is no sound device, only that AudioTrack accepts the data), touch feel, memory
  pressure (the emulator's heap limit is 576 MB with `largeHeap`).
* Timing-dependent behaviour changes: a page whose script runs late (render-blocking wait 1 s on the phone) shows its video before the script has attached
  listeners. Write test pages so they do not depend on that (`video.html` checks `a.paused` at `timeupdate`, not the `playing` event).

## Setup (about 10 minutes the first time, of which the boot is 5-7)

```
SDK=$HOME/android-sdk
mkdir -p $SDK/cmdline-tools && cd $SDK
curl -sSL -o clt.zip https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip
unzip -q clt.zip -d cmdline-tools && mv cmdline-tools/cmdline-tools cmdline-tools/latest
export ANDROID_HOME=$SDK PATH=$PATH:$SDK/platform-tools:$SDK/cmdline-tools/latest/bin
yes | sdkmanager --licenses >/dev/null
sdkmanager "platform-tools" "emulator" "system-images;android-30;google_apis;x86_64" "platforms;android-30"
echo no | avdmanager create avd -n test -k "system-images;android-30;google_apis;x86_64" -d pixel_5
echo "sdk.dir=$SDK" > /home/user/palladium/local.properties     # in .gitignore

ANDROID_I_WANT_MY_TCG=yes nohup $SDK/emulator/emulator -avd test -no-window -no-boot-anim -accel off -gpu swiftshader_indirect \
  -no-snapshot -no-metrics -memory 4096 -cores 4 > emu.log 2>&1 &
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 10; done
adb root
for s in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $s 0; done
```

The Gradle build downloads the SDK platform 35 and build tools it needs by itself (licenses were accepted above): `./gradlew :app:assemblePreview` takes
3.5 minutes cold, 40 s warm. Build the **preview** variant (`app/build/outputs/apk/preview/app-preview.apk`): the debuggable `debug` APK runs with the JIT
limited and is even slower. The preview build is not debuggable, so `run-as` does not work, but `adb root` does.

### Problems met, and what fixed them

* **The boot finished twice**: `sys.boot_completed` was 1 at about 7 minutes (the Gradle build was running at the same time), then system_server died once
  (`DeadSystemException` in every process, `Can't find service: package`), and restarted. Wait until `adb shell service list` has 175 entries and `package:`
  is in it before installing. Do not run Gradle while the emulator boots.
* **`adb install` hangs or leaves a half install** ("Activity class ... does not exist", `pm path` answers, `resolve-activity` says none): the call
  was killed by a `timeout` before it finished. Let it run (up to 2 minutes), or `adb shell pm uninstall app.palladium.browser` and install again.
  Run installs in the background and poll.
* **Everything is crawling after the restart** (guest load average 25, `screencap` times out, `am start` reports `Status: timeout`): the Google apps
  (gms, search, docs, maps, ...) start up and thrash. Disable them once:
  `for p in com.google.android.apps.docs com.google.android.googlequicksearchbox com.google.android.apps.maps com.google.android.youtube com.google.android.gm com.google.android.apps.photos com.google.android.apps.messaging com.google.android.videos com.android.vending com.google.android.gms com.google.android.gsf; do adb shell pm disable-user --user 0 $p; done`
  The guest load average falls to about 8.
* **"System UI isn't responding" dialog** covers the screen and takes the focus (`dumpsys window | grep mCurrentFocus` says `Application Not Responding`):
  tap Wait, at (336,1275) on the 1080x2340 screen. The app's own window is behind it, nothing is wrong with the app.
* **Screenshots**: `adb exec-out screencap -p > x.png` sometimes gives a truncated file when the guest is busy. Use `screencap -p /sdcard/s.png` and
  `adb pull`, and shrink it before looking (`ffmpeg -i s.png -vf scale=540:-1 s.jpg`): the image reader refuses 1080x2340.
* Long `adb` calls: wrap each in `timeout`, and run anything that can take over 2 minutes in the background and poll for its result.
* Gradle tests run with the emulator up are slower and two timing tests (`MediaScriptTest.eventsPromisesAndTimeRangesThroughAMutedPlay`,
  `TapTest.everyTapWritesOneLineSayingWhatHappened`) failed once under that load and pass alone (and without the emulator's CPU use). Rerun alone before suspecting a change.
* Never `pkill -f emulator` (it kills your own shell): `kill $(pgrep -f "[q]emu-system")`.

## Running the self-test on the emulator

```
scripts/emulator-selftest.sh [apk] [time-scale] [plan]      # defaults: the preview APK, 8, scripts/emulator/emulator-plan.json
OUT=/some/dir scripts/emulator-selftest.sh none 8           # "none": do not install, use what is on the device
```

What it does: starts `scripts/emulator/serve.py` (ports 8000 and 8001 = two origins; Range requests; `/log?m=` writes a line to `$OUT/pages.log`, which is how
the test pages report PASS/FAIL), `adb reverse tcp:8000 tcp:8000` and 8001, installs the APK, copies the plan next to the pages as `plan.json`, starts the app with

```
adb shell am start -n app.palladium.browser/.MainActivity --ef timescale 8 --es selftest_plan http://localhost:8000/plan.json
```

waits for `/sdcard/Android/data/app.palladium.browser/files/selftest.zip` and pulls it (with `selftest-report.txt`) to `$OUT`. With the time scale 8 the 15-step plan
takes about 17 minutes. The zip is the same report + JPEGs the phone makes.

The adb extras (handled in `MainActivity.handleAdbIntent`, **debug and preview builds only**, since the activity is exported):

| Extra | Meaning |
|---|---|
| `--ef timescale N` | `Page.timeScale = N` (1..100) for the rest of the process: multiplies the script budget (5 s), the initial-scripts timeout (15 s), callback/long-task caps, the click budget and stall wait, the stylesheet wait (20 s), the render-blocking wait (1 s), the frame and live-load waits (3 s). The phone's value is 1.0 and changes nothing (`Page.scaledMs`). Pages made before the extra arrives keep their budgets, so send it when starting the app (`am force-stop` first). |
| `--es selftest_plan P` | Start the self-test at once (no dialog). `P` is an `http(s)://` URL, a file the app can read, or `shipped` (the plan in the APK). The plan's waits, screenshot times, action times and `seconds` are multiplied by the time scale (`SelfTestPlan.scaled`), and the runner's 60 s load timeout too. When the run ends the zip and report are copied to the app's external files folder. |

The report's header says `time scale: 8.0 (slow device ...)`. Do not compare its timings with a phone report. The shipped `plan.json` is unchanged by all this.

### The local plan and pages

`scripts/emulator/emulator-plan.json` (parsed by `EmulatorPlanTest`, which also checks that every step's page exists) and `scripts/emulator/pages/`:

| Page | Exercises |
|---|---|
| `video.html` | muted autoplay `<video>` (H.264 + AAC MP4, 6 s), a `controls` video played by a script tap and by tapping its picture, two `<source>`s with the first unplayable |
| `audio.html` | AAC (m4a) and MP3 `<audio controls>` played together from a script button |
| `mse.html` | MediaSource, a fragmented MP4 appended in 40 KB pieces, `endOfStream`, playback |
| `frames.html` + `inner.html` | same-origin frame (port 8000), cross-origin frame (port 8001), `postMessage` both ways, `contentDocument` access, a written `about:blank` frame |
| `worker.html` + `worker.js` | file worker, blob worker, worker `fetch`, `terminate` |
| `form.html` | text, password, textarea: tap, type, Enter, GET submit (the page shows the submitted query) |
| `long.html` | a 9800 px page scrolled in steps |
| `mem.html?n=1..6` | a heavy page (1500 cells, 20000 objects, 2 workers, two frames, an interval) visited six times in one tab: the report's `heap MB end` column must stay flat |

Results: the page prints PASS/FAIL lines (also visible in the screenshots) and sends each to the server (`pages.log`); the report has the `media:`, `tap:`, `memory:`
and `watchdog:` lines. Regenerate the media with ffmpeg if needed: see the commands in the commit that added them (H.264 baseline 320x240 15 fps GOP 15 + AAC 64k;
`frag.mp4` with `-movflags frag_keyframe+empty_moov+default_base_moof`).

## Bugs the first runs found (all fixed)

1. **Two playing media elements paused each other** (`media: #2 paused (audio focus lost)` when an AAC and an MP3 clip played together): every `CodecPlayer` made its own
   `AudioFocusRequest`, and Android sends the earlier request a LOSS when another request of the same app arrives. Now one app-wide request (`AudioFocusHub`) is shared and a
   loss from outside pauses all holders.
2. **MediaSource duration stayed +Infinity after `endOfStream()`** for a fragmented MP4 without a total duration: the controls showed "0:06 / live" and the element never
   reached its end. The prelude's `endOfStream` now sets the duration to the highest buffered end when it is not finite (test `endOfStreamGivesAnUnknownDurationTheBufferedEnd`).
3. **Self-test typing was overwritten by the native editor** (not a user bug): tapping a field opens an Android `EditText` over it, and a plan's `type` action wrote the field
   value behind it; when the next field took focus the editor wrote its old (empty) text back, so the form was submitted empty. A plan's typed text now goes into the open editor too
   (`SelfTestController.syncEditor`).

Second run after the fixes (17 minutes at scale 8): 0 FAIL lines, no crash or ANR of the app in logcat (ANR dialogs were only SystemUI and the Google apps), MP3 and AAC advance together,
the form is submitted as `?user=Ada&pw=secret&note=two+words`, MediaSource `dur=6.023219`.

## Seen, not changed

* With an autoplaying video, the first script of the page ran 42 s late at time scale 8 (`scripts 51889 ms`, the media log shows the script's first call at +42 s): every video frame
  repaints the page (NOTES-media.md "Not done") and on the slow guest the paint/layout thread keeps the page's monitor busy. Not seen on the phone; the cure listed in NOTES-media.md
  (repaint only the video's rectangle) would help it too.
* The first frame of a 320x240 clip took 9 s on the emulator (software decoder), 72-219 ms on the phone.
* Heap over the six heavy pages stayed between 34 and 51 MB (no growth): the pages are let go of.

## Testing the release build (minified, signed) on the emulator, with real sites

The release APK is what users get, so it is tested unchanged: no test flag in it. Palladium's `HttpClient` uses `HttpURLConnection`, which follows Android's
global proxy setting and the system trust store, so both are set up on the emulator, not in the app. (Targets API 35, so user-installed CAs are not trusted: the
CA must go into the *system* store.)

```
# 1. a throwaway key, outside the repo (never commit a keystore; *.p12, *.jks, *.keystore are in .gitignore)
keytool -genkeypair -storetype PKCS12 -keystore /tmp/relkey/test.p12 -storepass testpass123 -alias testkey -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Palladium Test"
PALLADIUM_KEYSTORE_FILE=/tmp/relkey/test.p12 PALLADIUM_KEYSTORE_PASSWORD=testpass123 PALLADIUM_KEY_ALIAS=testkey gradlew.bat :app:assembleRelease -PversionName=9.9.9 -PversionCode=77
#    -> app/build/outputs/apk/release/app-release.apk (about 1 MB) and app/build/outputs/mapping/release/mapping.txt. Without the three variables it is unsigned.
# 2. proxy CA into the system trust store, no -writable-system needed (a tmpfs over the cacerts directory; lasts until the emulator restarts)
adb root
H=$(openssl x509 -in /root/.ccr/agent-proxy-ca.crt -subject_hash_old -noout)
adb push /root/.ccr/agent-proxy-ca.crt /data/local/tmp/$H.0
adb shell "mkdir -p /data/local/tmp/cacerts && cp /system/etc/security/cacerts/* /data/local/tmp/cacerts/ && cp /data/local/tmp/$H.0 /data/local/tmp/cacerts/ && mount -t tmpfs tmpfs /system/etc/security/cacerts && cp /data/local/tmp/cacerts/* /system/etc/security/cacerts/ && chown root:root /system/etc/security/cacerts/* && chmod 644 /system/etc/security/cacerts/* && chcon u:object_r:system_file:s0 /system/etc/security/cacerts/*"
# 3. the agent's HTTPS proxy (container 127.0.0.1:34979 here; see /root/.ccr/README.md) as the guest's global proxy; it only does CONNECT, which is what https needs
adb reverse tcp:34979 tcp:34979
adb shell settings put global http_proxy localhost:34979
# 4. the preview and release APKs have different signatures: uninstall one before installing the other (same application id); install in the background
adb uninstall app.palladium.browser; adb install -r app-release.apk
adb shell am start -a android.intent.action.VIEW -d https://en.wikipedia.org/wiki/Cat app.palladium.browser
```

Afterwards `adb shell settings put global http_proxy :0` removes the proxy. The release build has no adb extras (`ui_open`, `timescale`, `selftest_plan`), so screens are
reached by tapping (menu at 1006,126 on the 1080x2340 screen; Settings at 150,2092 in the open menu; the tab count at 886,126), and pages by the VIEW intent above.
Checks that matter for R8 problems: `adb logcat -d | grep -iE "ClassNotFound|NoSuchMethod|NoSuchField|VerifyError|AndroidRuntime|FATAL"` is empty, and
`grep Palladium` finds nothing at all (the release build writes no log lines), and `files/` has no `diagnostics.log`. Turn JavaScript on in Settings and load a page again:
Wikipedia and duckduckgo.com run their scripts in the minified build. Wikipedia answers 429 ("automated request") after several loads from this address; wait a few minutes.
