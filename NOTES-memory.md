# Memory: pages left behind after navigation (NYT/MDN then other sites)

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, kept current at every commit.

## Problem
Device log (512 MB heap, one tab): "low N MB since the last load" climbed 24 -> 259 -> 342 -> 370 MB over NYT, BBC, Wikipedia, timeanddate: something of an earlier page stayed reachable.

## Method
- `MemSoak` (desktop) visits several sites in ONE `Tab` (the app's path: `Tab.load` replaces the `Page`, old one `shutdown()`), JS on, forced GC and `used()` after every load. New: `SOAK_SNAPS=dir1:dir2:...` replays several recorded snapshots in one `HttpClient` (`Snapshot.installMulti`), so the five sites can be visited offline. `SOAK_SITES` lists the URLs (NYT's snapshot key is `https://www.nytimes.com` without a slash; Wikipedia's is `en.m.wikipedia.org/wiki/Cat`; timeanddate has no snapshot here).
- Script: `/tmp/claude-0/soak/run.sh` (java -Xmx512m, settle 3 s). Retaining path: `SOAK_PATH=1` (RefPath by reflection from every engine static, needs the `--add-opens` flags, see MemSoak/RefPath) after a NYT -> BBC visit.
- Cancelled loads: `SOAK_SITES` entries of the form `url!ms` navigate away `ms` after the load started without waiting (the tablet's "nytimes.com, then nytimes.com again, cancelling the first"). `SOAK_SIZES=<depth>` (`RetainSizes`) prints approximate bytes retained from the live page by field chain and class (a BFS tree, not a dominator analysis). `SOAK_HISTO=1`: class histogram. `SOAK_DROP=1`: shared caches emptied before each measurement.
- Snapshots used (all replayed offline): MDN `snap4/mdn`, NYT `snap3/nyt`, BBC `snap/bbc`, Wikipedia desktop `snap5/wikid` (recorded in this session, en.wikipedia.org/wiki/Cat), timeanddate `snap5/tad` (recorded in this session; a tiny page: 7 files).

## Finding 1 (the leak): `MatchContext.NONE` cached shadow roots in a static
Reproduction (512 MB heap, one Tab, MDN, NYT, BBC, Wikipedia, timeanddate, then the same five again; live set after GC):
the live set after NYT was 300 MB, after BBC 469 MB (BBC alone is about 207), then flat at 467-471, and the second round ran out of memory (OutOfMemoryError in palladium-show/layout, pages with 10 elements). Same shape as the tablet log.
Path (SOAK_PATH after NYT -> BBC): `static MatchContext.NONE -> .scoped (IdentityHashMap<ShadowRoot, MatchContext>) -> ShadowRoot -> Node.document -> Document.insertionHook -> ScriptRunner -> Page`.
Cause: `StyleEngine.ctx` defaults to the process-wide `MatchContext.NONE`; `collectScoped` calls `ctx.scoped(shadowRoot)`, which stored one context per shadow root in NONE's own map ("the shared NONE is never changed" said the comment, but it was). Every shadow root ever styled (NYT's video elements, MDN's Lit components) kept its document, page, realm, module map, timers and render tree for the life of the process. Introduced by 02042ea (Shadow DOM, in the bb4b98c range); the speed work (fb98dc2), modules (e99e037) and web APIs (8550d96) are not involved (not rebuilt and bisected: the code path and the retaining path identify it; the commit is from `git log -S"fun scoped(root"`).
Fix: `scoped()` on NONE returns a fresh context and caches nothing. Test: `PageReleaseModulesTest` (see below).

## Other paths checked (nothing found)
SOAK_PATH after: NYT -> BBC; NYT cancelled at 1.2/2.5/6/9 s (x4, module fetches and compiles in flight) -> BBC; MDN, NYT, BBC, Wikipedia, timeanddate, MDN. "none found" each time after the fix. Once a path ended in a `palladium-fetch` thread of an already shut-down page (the factory lambda holds the Page): a worker that had not exited yet after `shutdownNow()`, gone a moment later (the next run of the same sequence found nothing); not a leak.
Not retained: the compiled-code cache (SOAK_DROP changes nothing: 285 vs 286 MB), module map and `import()` bookkeeping, custom element registry, TreeWalker registries, template contents, timers (all unreachable after `Page.shutdown()` once the static is fixed).
`app/` read, not changed: `PageView` keeps `tree` (a RenderTree of the old page) only until its next layout (reset to null when `tab` is set, replaced by `ensureLayout()` after every invalidate); `MainActivity` uses `t.page` at the time of each call and keeps no page. No retention found there.

## Tests
`PageReleaseModulesTest` (engine): (1) four sites x2 rounds + a Back-less return in one Tab: ES module with static import (a 200-function padded module for the shared code cache), dynamic `import()` and a never-answered `import()` at close, custom elements whose constructor attaches a shadow root with `adoptedStyleSheets` and `<style>`, a host with a shadow root cloned from a `<template>`, 300 timers and an interval; after the Tab moves on, WeakReferences to every Page, Document, RenderTree and shadow root must clear, and `MatchContext.NONE` must hold no roots. (2) a load cancelled while a static dependency is still downloading (3 times). Without the fix the first test fails (9 roots cached); both pass with it.

## Before / after (MemSoak, 512 MB heap, replays, live set in MB after GC, settle 3 s; `/tmp/claude-0/soak/run.sh`)
| load | before (854a0bb), round 1 | after, round 1 | before, round 2 | after, round 2 |
|---|---|---|---|---|
| MDN | 19 | 19 | 471 | 68 |
| NYT | 300 | 287 | 505 (OOM follows) | 292 |
| BBC | 469 | 206 | 505 | 209 |
| Wikipedia Cat (en.wikipedia.org) | 467 | 134 | 505 | 69 |
| timeanddate worldclock | 468 | 59 | 506 | 19 |
After: round 2 is not above round 1 (MDN 68 vs 19, Wikipedia 69 vs 134, timeanddate 19 vs 59: the differences are the shared caches (compiled scripts, text pieces) and when the last GC ran, in both directions; NYT 287 -> 292, BBC 206 -> 209). Before: from NYT on the live set sits at 470-506 MB and later pages fail ("elements 10": the error page).
Script error counts (LoadProfile replays, before = 854a0bb, after = this branch): MDN 0, NYT 3, BBC 0, Wikipedia 0: unchanged; scripts found/run unchanged. Engine tests 507, all green.

## Finding 2: style matching on NYT (tablet profile: `matchPseudo:179`)
Line 179 of `Selector.kt` is the `"is", "where"` branch. Counting selector tests in one NYT load (instrumented, not committed): 9.0 M tests came from the universal bucket (rules without an id/class/tag key on their subject, tried on every element) against 0.42 M by tag and 0.05 M by class. Of the universal tests: `:is(...)` alone as the subject 6.4 M (72%), plain `*` 0.40 M, `:root` 0.27 M, `:where(...)` 0.23 M (as ::pseudo-element rules), pseudo-element-only 0.22 M, attribute-only 0.18 M, `:nth-child` 0.17 M, `:not(...)::x` 0.15 M, `:first-child` 0.13 M. 28 distinct subject shapes in all.
Fix (small, safe): a rule whose subject is only `:is(...)`/`:where(...)`/`:matches(...)` is filed under the id/class/tag key of each alternative (only when every alternative has one; otherwise it stays universal). An element that finds the rule under two keys adds it once (`Indexed.multi`). Universal tests 8.98 M -> 2.05 M (-77%). Test: `IsSubjectIndexTest`. Wall-clock effect not reliably measurable here: style pass time per element varies by 30% between identical runs on this machine (0.158 / 0.153 / 0.123 ms per element in three runs, before / after / after).
Not done (follow-ups): `:root`, `*`, attribute-only and `:nth-child`/`:first-child` subjects still go to every element (about 1.2 M tests together); `CustomProps.extend/getFlat/flat` and `StyleEngine.buildStyle:422-428` (10% of the layout thread on the device) not looked at; style passes run 17-24 times over 10-18 k elements (forced layouts from scripts), the larger lever.

## Finding 3: what a single NYT load allocates and holds (this container, JFR ObjectAllocationSample at the "profile" setting, scaled estimate 3.7 GB with the paint thread; the tablet's 2.5 GB counts the load only)
Allocated by thread: palladium-js 2.1 GB, palladium-fetch 0.77 GB (downloads, decoding, compiling modules), ui/paint 0.56 GB (MemSoak's own scroll paints, not in the load), loader 0.11, layout 0.08. By first engine frame: JS compile pipeline (Lexer 346 MB, Parser 220, Analyzer 189, Compiler 138+134) about 1.0 GB = 28%: NYT compiles about 360 module files; `Lexer.next` makes a `Token` object per token (173 MB of Token) and `Lexer.identName` 83 MB of strings; style 238 MB (`matchesOf`, `buildStyle` lambdas); `NetApis` lambda (fetch/XHR body copies) 105 MB; JSON parser 82 MB; paint (PathData, Painter) 235 MB; layout (BoxBuilder, InlineLayout) 190 MB. Top classes: byte[] 715 MB, Object[] 310, ArrayList$Itr 249 (iterating lists in hot loops: allocation, not retention), Token 173, double[] 164, HashMap$Node[] 146, ArrayList 131, LinkedHashMap$Entry 125, int[] 124, String 114, Prop 101.
Held after the load (live set 286 MB with JS on, 39 MB with `JS=0`, so about 245 MB is the script side; dropping the shared caches changes nothing): histogram: byte[] 85 MB (990 k arrays: Strings), int[] 40 MB (193 k: bytecode), Prop 25.6 MB (800 k property cells), String 24 MB (992 k), Object[] 14.6 MB, HashMap$Node 10 MB, LinkedHashMap$Entry 10 MB, JSObject 5.8 MB (144 k), VarInfo 6 MB, FunctionCode 5 MB (63 k), JSArray 4 MB, Closure 3 MB. By owner (RetainSizes, depth 4, first path reached, approximate): `realm.vm` 72 MB, `ScriptRunner.modFetches` 44 MB (the table of compiled modules: every module's top-level `FunctionCode` stays after it ran; also referenced from `realm.modules` 27 MB), `realm.global` 21 MB, `timers.queue` 20 MB (3000+ pending timers with closures), `doc.customElements.byCtor` 20 MB (what the constructors' closures reach, not the registry itself), `tree.styles` 16 MB, `layoutBridge.cache` 15 MB, `realm.arrayProto` 9 MB, `doc.shadowListener` 9 MB, `sheets.elementData` 7 MB.
Not fixed (not cheap): releasing a module's top-level code after it has run needs the module record and dynamic `import()` of an already loaded module to work without it; a Token-less lexer is a rewrite of the speed-sensitive front end.

## What to look for on the tablet (ART, not verified here)
After this build: visit NYT, then BBC, Wikipedia, timeanddate: "low N MB since the last load" at BBC should be near BBC's own size (about 150-250 MB with a 512 MB heap), not 259+ and not growing from site to site; a second round of the same sites should show about the same low values. A cancelled NYT load (NYT, then NYT again) should leave the second load's "low" at the first page's level only if the first page's scripts were still running when the log line printed. If "low" still climbs after NYT, take `jcmd GC.heap_dump` equivalent is not available on ART; use the log's "after dropping caches" figure: it should now be close to the page's own size.

---

# 2026-11-15: the OutOfMemoryError crash on the tablet (NYT, then BBC; build c3abad3)

Branch `nyt-memory`, published to `claude/vibrant-pascal-rjo805` after each step. Steps: (1) OOM must never kill the app, (2) release the old page before the new one loads, (3) why an open NYT page grows 260 -> 430 MB, (4) hold less, (5) the grey boxes.

## The crash, read from the log
Heap 502/512 MB; the exception was thrown on `palladium-profiler` (`Thread.getStackTrace` allocating 24 bytes) and nothing caught it: the sampler thread had no handler, so the default handler (`CrashReporter`, then Android's) ended the process. The profiler was only the thread that happened to allocate first once the heap was full: the BBC load ran with the old NYT page still alive (see step 2) and 511/512 MB in use, so any thread could have been the victim. The sampler is also the worst citizen for this: it allocates every 15 ms (a `StackTraceElement[]` per watched thread, maps, strings) and it runs exactly when the app is slowest.

## Step 1: containment (done)
- `Profiler`: the sampler never starts a session and stops sampling while the heap is over `Memory.PRESSURE` (`memoryTight()`; its samples are thrown away, the session's report is skipped); the whole loop is inside `catch (Throwable)`: on any error it clears its buffers, marks the open sessions `lost`, forgets its thread list and ends itself. A later `begin()` starts a fresh sampler; the second failure switches sampling off for the process. The next `end()` hands out a line `profiler: stopped after OutOfMemoryError`. Building a report is guarded too (an OOM there gives no profile line, not a failed load).
- `Memory.guard(thread)`: every engine and app thread now has an uncaught-exception handler (`palladium-js`, `-timeout`, `-fetch`, `-fonts`, `-cache`, `-loader`, `-layout`; `-show` and the watchdog catch inside). An uncaught OutOfMemoryError (or one as the cause) is contained by `Memory.threadFault`: shared caches dropped, every registered `Tab` (`Memory.Victim`) stops the scripts of its shown page and its loading page, and `TabListener.onOutOfMemory` tells the UI; anything else still goes to the default handler (the crash report), unchanged.
- `ScriptRunner.submit` (the load's `run()` and friends, whose Throwable lands in a Future nobody looked at) now calls `outOfMemory()` for an OOM.
- `Tab.load`: every Throwable ends the load as a failed one (before, a `StackOverflowError` or any other `Error` was rethrown into the executor's Future: the tab stayed "loading" for good); the error page itself is built inside a try, so with the heap full the old page stays and the listener still hears of it.
- App (`app/`): see the list in the final report.
- Tests (`OomContainmentTest`): OOM injected into the sampler (no default-handler call, one notice, new sampler works, second strike turns it off), sampler under forced pressure, OOM in a timer (page scripts stop, page still lays out), an engine thread dying of OOM with a live NYT-like page (scripts stop, listener told, tab loads the next page, a plain exception still reaches the default handler).

## Step 2: release the old page before the new one loads (done)

What the code did: `Tab.load` kept the shown page fully alive (scripts, timers, realm, module map, 300+ MB on NYT) until the new page showed (`showEarly`, 1 s after its document arrived at the latest) or finished loading; only then `old.shutdown()`. A page whose long task was running (NYT's React task of several seconds, a 17 s inline script) simply went on running next to the new page's own load; each page has its own script thread, so the new page was not queued behind it but fought it for CPU and, above all, for heap. A failed load (error page) never shut the old page down at all: its timers kept running unseen (a real leak, found while testing). On the tablet the NYT -> BBC step also had a second NYT page in flight (the log's `51 sheets requested, 52 loaded, 6747 rules` line is NYT's sheet count, BBC has none: a reload/history entry of NYT that the BBC navigation cancelled: `scripts: stopped (load cancelled)`), so at the moment BBC's document arrived the heap held the old NYT page (~430 MB) plus half of another one.

Fix:
- `Page.retire()`, called by `Tab.load` on the loader thread as soon as the new document's response is known to be renderable (a failed request, a download or a cancelled load leave the shown page alone), before `p.loadResponse(resp)` parses it or fetches anything: the old page's `ScriptRunner.release()` (`shutdown` + `realm`/`host` set to null: the running task is interrupted through `Realm.interrupted`, which the VM polls every 64 k ops and every native loop polls, and finishes with its own references; nothing waits for it), its fetch pool and font timer are shut down and its downloads aborted, its parsed-style caches are cleared, and `Document.detachScripts()` runs on a short-lived thread (it needs the page monitor, which an unwinding task still holds; the loader never waits for it): it clears the document's hooks (`insertionHook`, `customElements`, mutation/removal/attribute/shadow listeners), every node's `userData` (the JS wrapper, which holds the realm through its prototype), `Element.customDef` (the custom element definition: it held a closure and so the whole realm) and turns script-made `adoptedStyleSheets` into plain text copies, walking the light tree, shadow trees and template contents. What is left is the document, its render tree and its images: the page stays on screen as a still picture until the new one replaces it (so no white flash while a slow server answers).
- `Page.release()` (at the swap in `showEarly`, at the end of the load and when the error page replaces it): `retire()` plus the decoded images and the render tree are dropped.
- Test `PageRetireTest` (3 cases, a local HTTP server): the old page's Realm must be collectable within 5 s of the new document arriving while the new page's own 6 s script is still running (checked with and without a 12 s busy loop running on the old page when the navigation starts), the old page stays displayed (document and render tree kept until the swap), no node keeps a wrapper; and a failed request releases the old page (it was leaked before). The retaining path that the first version missed (`Element.customDef -> CeDefinition.ctor -> Closure -> Realm`) was found with `RetireProbe` (desktop harness: A -> B in a tab, `RefPath` from the old page to a Realm).

The UI watchdog (2.8 s): the log shows the main thread idle in `MessageQueue.next` and `palladium-loader` waiting in `FutureTask.get` (that is the second BBC load waiting for its own script thread: nothing on the UI thread waits on the loader or on a script). Nothing in `app/` or the engine makes the UI thread take the page monitor or wait for a Future (`PageView` reads `Page` fields without locks; layout and scripts run on their own threads; `Tab.click` answers asynchronously). What fits: at 511/512 MB the allocation stalls of ART's collector. A thread that allocates while the heap is full waits for a blocking GC; the watchdog's ping needs the UI thread to allocate (a `Message`, the posted lambda), and `Memory.check` itself calls `System.gc()` twice per relief (an explicit blocking collection). So the stall is a symptom of the heap being full, not a lock. Cannot be verified here (HotSpot, not ART); what to look for on the device: a `watchdog:` line right after a `memory:` line with the main thread idle.

## Steps 3 and 4: why an open NYT page grows, and what a loaded page holds

Method (all in `MemSoak`, desktop, new switches): `SOAK_DWELL=<s>` keeps the NYT tab open with a scroll paint every 2 s and prints the live set (after GC) every `SOAK_DWELL_EVERY` s together with the script runner's queue sizes and the DOM size; `SOAK_SIZES_AT_DWELL=<depth>` runs `RetainSizes` there (needs a big `XMX`: 9g for a 1 GB page; it takes minutes); `SOAK_JSLABELS=1` adds a table by JS owner (class, constructor name or first keys of the script objects, with counts), the bytes held by function source texts and the duplicate-string statistics; `SOAK_JSFIND=<ctor>[:detached]` finds the first script object of that constructor (optionally one whose DOM node left the document) and prints the retaining path (`SOAK_SKIP=.VM.freeFrames` skips a path); `SOAK_EXPERIMENT=1` clears module tables and caches by reflection and prints the live set between steps; `SOAK_JSLOG=1` the page's console and error lines; `SOAK_FONTS=0` like the tablet build (c3abad3 has no web fonts); `run-live` = no snapshots, the real site through the proxy. 512 MB runs use `java -Xmx512m` like the tablet.

Finding A: the live NYT page needs about 900 MB in this engine, and the growth is the page finishing its hydration. Live network, 4 GB heap, no guard: live set 260-290 MB at 3 s after the load, 690 MB at 25 s, 880 MB at 50 s, then flat at 900-935 MB (DOM 7,570 elements; React: 185 k `FiberNode` objects, 340 k hook cells; 67 MB of ArrayBuffers; Apollo and election data). On the tablet the guard (`Memory.check`, 85% = 435 MB) stops the page's scripts long before that: the 260 -> 430 MB climb in the log is hydration going on (the long React tasks), then the cache drops (`now heap 369/430`) and finally the stop. So it is the page's own data in our object model, not one leak of ours; but the fixes below are ours. The recorded NYT snapshot is not a faithful stand-in for this: it lacks lazy chunks (`WelcomeAd`, `DesktopLogoNav`, `NestedNav`: "not in the snapshot"), React keeps retrying and the replay grows by 7 MB/s without end (to 3 GB), so replay numbers for "NYT open for minutes" are the guard's ceiling (447-481 MB), not a plateau.

What was ours (fixed in `399064d` and before; tests in brackets):
1. **Event listeners lived in a hub-wide map** (`EventHub.listeners`, an `IdentityHashMap` keyed by wrapper): every node that ever got a listener stayed reachable for good, removed from the page or not, and through its `__reactFiber$` property a whole detached React tree. Found with `SOAK_JSFIND=Yr:detached` (`Yr` = React's FiberNode in NYT's bundle): `Document.shadowListener -> EventHub.listeners -> NodeObj -> slots -> fiber`. Listeners now live on the target object (its private-elements table, under a key scripts can't name). Alone it did not change the replay's growth (the retry loop dominates), but it is a leak by construction.
2. **Cleared timers stayed in the queue until their due time** (`clearTimeout` only removed the id from `pending`; `dropCancelled` drops from the head only): code that re-arms a long timeout per event (idle and debounce timers) piled up closures with the scopes they captured: 1,161 queued vs 22 live after 90 s in the replay (the earlier note saw 3,000+: "timers.queue 20 MB"). `setTimeout` now purges cancelled entries when the queue is over 512 and more than 3x the live ones (`TimerQueueTest`).
3. **Pooled VM frames kept stale operand-stack entries** (`VM.release` leaves them on purpose, they are never read before reuse), and React's reconciler leaves fibers there: `VM.freeFrames[n].stack[k]` was the shortest retaining path to detached fibers. `VM.scrubPools()` clears them when a script task ends (`ScriptRunner.guarded`).
4. **Function source copies** (`FuncNode.source = src.substring(...)` per function, nested functions copied again at every depth): 63 k functions held 29 MB of chars (22 MB distinct). `FunctionCode` now keeps a range into the script's text (which it already referenced as `script`) and cuts `Function.prototype.toString` out of it on demand.
5. **Duplicate short strings**: 996 k String objects at 3 s, 110 k distinct values (40 bytes of String and byte[] headers each). `Intern` (bounded: 32 chars, 30 k entries, cleared with the shared caches) for JS identifiers and short string literals (`Lexer`) and CSS property names and short values (`CssParser`): 520 k objects.
6. **`Prop` (every data property of every script object) carried two empty accessor fields**: 32 bytes, now 24: the getter/setter pair is an `Accessor` object that only accessor properties have (`getter`/`setter` stay as properties, `isAccessor` is `acc != null || flag`).

Step 4, module code: measured, not worth it. After the NYT load (360 module files), clearing `modFetches` frees 10 MB, and dropping every `ModuleRecord`'s top-level `FunctionCode` another 3 MB (live 310 -> 297 MB): the 44 MB and 27 MB in the earlier note were first-path attributions of data that stays alive anyway (nested functions' code, closures). Not done also because `whenGraphReady` walks `modFetches` for a later `import()`, so removing entries would refetch and recompile modules that are already linked. The HTTP memory cache (24 MB LRU) and the compiled-script cache hold nothing the page doesn't (dropping them: 299 -> 299/300 MB).

Where the heap is now (loaded NYT, replay, 3 s: about 290 MB; fully hydrated live: 820 MB): `byte[]` and Strings (JS texts, CSS texts, data), `Prop` 24 B each (6.3 M of them in the hydrated page: 150 MB), `JSObject` plus slot arrays, bytecode `int[]` 32 MB, boxed `Double`s. The next lever is not a cache: it is the object model (a `Prop` per property: values in the slots with the flags in the shape would drop ~20 B/property, ~120 MB on the hydrated page) and compact hook arrays. Not started (core of the VM).

| NYT live (4 GB heap, no guard), live set after GC | before (187d27e engine) | after |
|---|---|---|
| 3 s after the load | 293 MB | 223 MB (run to run +-30 MB: hydration progress at that second) |
| 25 s | 689 MB | 583 MB |
| 50 s | 879 MB | 792 MB |
| plateau (75 s, DOM 7,570 elements) | 900 MB (927 after close) | 819 MB |

## Step 2 numbers: MemSoak, 512 MB heap, replayed snapshots, live set in MB after a forced GC (`SOAK_FONTS=0 SOAK_DWELL=180 SOAK_DURING=1`; "17 s script": `SOAK_BUSY=17000`, a busy loop starts on NYT 0.8 s before the navigation, NYT open 120 s)
| | before | after | before, 17 s script | after, 17 s script |
|---|---|---|---|---|
| NYT loaded (3 s after load) | 235 | 194 | 234 | 237 |
| NYT open (3 min; 2 min with the script) | 472 | 481 | 455 | 447 |
| BBC starts loading (+0.3 s) | 510 (full) | 125 | 504 | 163 |
| BBC +1.5 s / +4 s | 509 / 509 | 118 / 144 | 509 / 509 | 120 / 145 |
| BBC loaded, +3 s | 472: error page, 10 elements (`OutOfMemoryError` on `palladium-show`) | 179, 1,438 elements | 452: load TIMEOUT after 120 s, still NYT | 172, loaded in 9.9 s |
| Wikipedia Cat | 472 (10 elements, OOM again) | 114 | 58 | 114 |
| timeanddate | 474 | 44 | 18 | 44 |
The replay of NYT is stopped by the guard at 85% of the heap in both columns (see finding A), which is why "NYT open" is the same before and after. Before: from the BBC step on the live set sits at 472 MB (the old page is never released and the new ones fail: the tablet's scenario, including the uncaught `OutOfMemoryError` on a `palladium-*` thread, which on the JVM only kills that thread and in the app killed the process). After: the old page's ~350 MB are gone 0.3 s into the next load. (Before, 17 s script: Wikipedia 58 and timeanddate 18 MB because the busy script had ended by then.) Script errors, replays (before / after): MDN 0/0, NYT 2/2, BBC 0/0, Wikipedia 0/0 (the found/run counts of ad scripts differ by a few from run to run: random ad selection). Engine tests: 589 green (the one timing-sensitive `WebFontPageTest` case failed once under load and passes alone).

## Step 5: the grey boxes on NYT at 1385 px (diagnosis only)
Compared Chromium (Playwright, Palladium's UA, 1385x764, full page) with Palladium (fonts on, 3 GB heap so hydration completes, 45 s after the load): masthead, date, nav and the lead column's text match. What is grey:
1. The 300 px strip at the top and the box at the top of the right rail: ad slots. Chromium has the same grey boxes (its ad slots are empty too, headless).
2. The lead picture/video area (white with a grey bar in Palladium, white in Chromium's first screen): `nyt-betamax` custom elements ("waiting for page to load", "set props before initial render"): the engine has no `<video>`, so no poster, and the player shows its control bar. Known gap (NOTES-nyt.md).
3. Skeleton blocks (`#ebebeb` rectangles and bars) for the story rows below the fold and the right rail ("Most Shared" thumbnails): NYT renders them until the component's placeholder intersects the viewport (IntersectionObserver); Chromium's full-page screenshot enlarges the viewport, so they are filled in the capture. In the app they fill in as the user scrolls, as long as the page's scripts still run: on the 512 MB tablet the guard has stopped them (log: `this page's scripts are stopped`), so whatever had not hydrated stays skeleton for good. Images are not the cause: 64 of 65 requested image URLs decoded (`17 of 81 <img> would draw`: the other 64 are in hidden menus, `box=null`); the one failure is a 0-byte tracking pixel.
Not fixed: it needs either the memory (above) or a page that is not stopped; nothing small.

## What to look for on the tablet (ART, not verified here)
- NYT -> BBC: `scripts: stopped (navigating away)` for the old page right after the BBC request starts, and `memory:` lines with low figures during the BBC load (BBC is about 180 MB); no `out of memory in layout` for BBC, no `profile:` line while the heap is over 85% (the sampler stays off), no app death: after an out-of-memory on a worker thread, the toast "Not enough memory: this page was stopped" and the log line `scripts: stopped (thread palladium-...)`.
- `profiler: stopped after OutOfMemoryError` means the sampler hit it and switched itself off (twice: off for the process).
- NYT alone will still reach `memory: heap >=435/512 MB, caches dropped` and then `this page's scripts are stopped`: the page needs about 820 MB fully hydrated. That is the designed outcome on 512 MB, now without the crash and with the page released on leaving.
- A `watchdog:` line with the main thread idle right after a `memory:` line = ART collector stalls at a full heap (see step 2).

## Layout regression check (2026-11-15): "style/box/layout 3x slower on the tablet after web fonts and the memory work"
Tablet report (Lenovo, Android 15, 1385 px, desktop Wikipedia Cat, JS on): earlier builds `17 layouts (2384 ms): style 584, boxes 537, layout 1262`, `scripts 4428 ms`, `15 GCs 2024 ms`; 9eae6fc `14 layouts (7704 ms): style 1857, boxes 1829, layout 4017`, `scripts 14878 ms`, `15 GCs 9286 ms (51%)`, measure time 150 -> 305 ms with the same 8,233 measure calls.

**Result of the bisect: nothing in the engine code reproduces it, on the desktop or in any counter.** Replays of desktop `en.wikipedia.org/wiki/Cat` (snapshot `snap/wikid`, recorded with 9eae6fc), 1385 px, `PROFILE_THROTTLE=3`, `-Xmx512m`, c3abad3 and 9eae6fc interleaved (5 runs each, medians; the machine was shared with another agent's NYT runs, so +-15% per run):

| Wikipedia Cat | c3abad3 (before fonts) | 9eae6fc |
|---|---|---|
| scripts (ms) / forced layouts (ms) | 6574 / 1837 | 6881 / 1981 |
| 14 layouts: style / boxes / layout (ms) | 802 / 480 / 1471 | 800 / 583 / 1485 |
| measure calls (ms) | 8233 (106) | 8233 (97) |
| GCs (count, ms) / MB allocated | 20, 224 / 994 | 20, 224 / 1004 |

Further checks, all flat: no `@font-face` in the page (`FONTS requested=0`; the wrappers cost one volatile read per measure call); allocation by phase (style 73 -> 70, boxes 230 -> 203, layout 305 -> 273 MB); `-XX:TieredStopAtLevel=1` (C1 only, a JIT-poor runtime) c3abad3 vs 9eae6fc, 3 runs each: scripts 3397-3659 vs 3437-3586 ms, style 716-775 vs 681-751, boxes 510-556 vs 497-591, layout 961-1055 vs 1015-1068; `jcmd GC.class_histogram` after the load: `WeakReference` 289 vs 290, `SoftReference` 388 vs 388, `PhantomReference` 49 vs 45, `ReferenceQueue` 40 vs 40, no `Cleaner`/`FinalizerReference` in either (the live set is smaller after: 1.15 M objects / 95.6 MB against 1.22 M / 100 MB); the new code paths are not hot (`VM.scrubPools`: 110 task ends, 2 ms in total; `Intern`: one ConcurrentHashMap lookup per identifier or short value; `Prop.acc`, listener tables on objects and `FunctionCode` ranges are off the style/box/layout path). The diff of `engine/src/main` and `app/src/main` between the two commits adds no WeakReference/WeakHashMap/SoftReference/ReferenceQueue/finalize/Cleaner and no thread that runs during a load (the `Memory.guard` calls only set an uncaught-exception handler).

**What the report itself says:** every phase got 2-4x slower at once: scripts 3.4x, style 3.2x, boxes 3.4x, layout 3.2x, GC time per collection 4.6x (135 -> 620 ms for the same count of collections and the same 8,233 measure calls), and even the platform's own `measureText` 2x (a native call the engine did not touch), with network waiting also longer (1,398 ms waiting for script downloads). Work counts are equal (block layouts and lines within 10%). A slowdown that uniform, GC and native calls included, is a slower CPU (or a runtime that is still warming up), not one algorithm that costs more: ART's collector is native code that does not run the engine's methods, so a code change can only make it slower by leaving more live objects or reference objects, and both are down here. Candidates that fit and that the code cannot rule out: the first loads after installing a new APK (ART runs a not-yet-profile-compiled app in its interpreter and JIT; the earlier numbers were from builds that had been used for several loads), power saving or a hot device, another process busy at the time.

**What changed because of this check**
- `Profiler.cpuProbeMs()`: a fixed amount of integer and allocation work, timed. A load's `profile:` header now says `load #N of this process, cpu probe X ms before and Y ms after`, and (app) `power save on/off, thermal status N, process up S s`. Two loads with the same probe time and different style/layout times mean code; the same load times with a probe 3x slower mean the device. `load #1` after an install is the cold-JIT case. Re-measure the tablet with these before concluding anything: load Wikipedia Cat three times in one process and compare #1 with #3.
- Real, smaller cost on pages that do declare web fonts (MDN, BBC), found while looking: with a face declared every measure call went through `Resolved.split` (a list and a `Seg` per call, and `compute` run again for every non-ASCII character), every draw call measured each piece again for the next piece's x (a platform `measureText` per drawn run; `MeasureCache` does not cache texts over 48 characters, so on a phone every long line was measured again on every frame), and every `ascent/descent/xHeight` walked the faces. Now `Resolved.uniform(text)` (no allocation) answers the common one-font case, `FontRunGfx` measures only between pieces, the code points below U+3000 are memoised in blocks, and the metrics spec is made once per `Resolved`. Desktop numbers do not show a difference (AWT's own font handling dominates the `ui` thread's allocation on pages with fonts), so this is a code-level saving, not a measured one.
- Guards (counters, not clocks): `LayoutCostGuardTest` (platform measure calls per layout stay near the number of distinct words and fonts, a second layout of the same page reaches the platform measurer zero times, the wrapper passes one call per call and the same `FontSpec` instance through, a source scan allows no finalizers/Cleaner/SoftReference/PhantomReference/ReferenceQueue and no more weak references/maps than the nine files that have them now, `Intern` stays under 30,000 entries, the probe shows in the load header); `WebFontPageTest.textInOneFontCostsOnePlatformCallToMeasureAndNoneToDraw`.

**Not verified (ART):** everything above is HotSpot on a 4-core container. Not measured: ART's per-collection time, the effect of the font-path changes on a phone, interpreter/JIT warm-up of a fresh install, thermal state. The probe and the device-state line exist to settle the first-load question on the next tablet run.

**Final table (same method, three builds interleaved; medians of 5 runs, BBC 3; replayed snapshots, 1385 px, `PROFILE_THROTTLE=3`, `-Xmx512m`; ms unless noted).** "fix" is this commit. The machine was shared with another agent's runs: read differences under ~15% as noise.

| | c3abad3 | 9eae6fc | fix |
|---|---|---|---|
| **Wikipedia Cat (desktop site, no web fonts)** scripts / forced layouts | 7499 / 1840 | 6964 / 1742 | 6239 / 1825 |
| style / boxes / layout (14 layouts) | 859 / 574 / 1614 | 827 / 572 / 1530 | 726 / 519 / 1431 |
| measure calls (ms) | 8233 (114) | 8233 (111) | 8233 (87) |
| GCs: count, ms; MB allocated | 18, 224; 1070 | 18, 246; 1021 | 19, 239; 1002 |
| **BBC News (deadline-bound, 16 s)** style / boxes / layout (28-30 layouts) | 331 / 218 / 940 | 365 / 183 / 1016 | 319 / 205 / 899 |
| measure calls (ms); GCs (count, ms) | 1215 (112); 32, 243 | 1304 (91); 33, 232 | 1220 (96); 34, 245 |
| **MDN float (3 web fonts)** scripts / forced layouts | 7745 / 1286 | 8496 / 1544 | 8387 / 1683 |
| style / boxes / layout (18-19 layouts) | 1037 / 234 / 543 | 1255 / 233 / 733 | 1311 / 280 / 858 |
| measure calls (ms); GCs (count, ms) | 947 (77); 31, 185 | 1044 (196); 50, 374 | 1016 (169); 60, 305 |

Wikipedia and BBC: no regression and no change from the fix beyond noise. MDN, the one site here whose fonts really load, is slower than before the fonts (style +20-25%, layout +35-55%, platform measure time 2.2-2.5x, 19 layouts for 18) and the fix does not bring it back: with a web font the page gets one more full pass when the font arrives (`pass 2: full ... styled 5025 of 5025`, though a font arrival changes no style), the platform measures a variable font slower (AWT here, `Typeface` on the tablet), and 3 fonts' arrival re-measures every word. Possible next step, not done: keep the style pass when only `fontSet.loadVersion` changed. The "MB allocated" and GC count of MDN are the desktop harness painting the page into `BufferedImage`s (JFR: 4.9 GB of `int[]` from `BufferedImage.<init>` on the `ui` thread; the page is taller once its font is in, so there are more screenshots), not engine allocation: engine threads allocate the same (palladium-js 326 MB, layout 12 MB).

---

# 2026-11-24: BBC after NYT, "low 253 MB since the last load" and a guard cache drop (tablet, build cc2e3dc)

Device: NYT open 120 s (heap 330 MB, no guard event, scripts live), then BBC: low 253 MB, heap climbed to 445 MB, the guard dropped caches (now 96 MB). Baseline BBC: low 74 MB.

**Cause: not a leak, uncollected garbage.** Desktop replay NYT (40 s and 120 s dwell) -> BBC, 512 MB heap, forced-GC live set: 438 -> 163 MB at +300 ms of the BBC load, 124-150 later: the old page IS unreachable. What differs on the device is the runtime: ART collects lazily, so the old page's ~250 MB of script heap sat in the heap as garbage until the heap filled; "low" (the lowest unforced heap at the layouts) therefore stayed high and the 85% guard fired on garbage, then `System.gc()` inside the guard freed it. Reproduced on desktop with `JOPTS=-XX:+UseSerialGC` (old generation collected only when full): BBC `low 227 MB`, vs 159 with G1. (`/tmp/claude-0/soak/run.sh` takes `JOPTS`.) The guard's cache drop (style texts, style cache, measurer, HTTP memory cache, shared compiled scripts/Intern/SVG/text pieces) frees little: the caches were not the culprit.

**Fix:** `Page.retire()`'s release thread, after `detachScripts`, waits (<= 2 s) for the old script thread to end (`ScriptRunner.awaitEnd`), drops its reference to the runner and calls `Memory.collectAfterRetire()`: one `System.gc()` when more than 96 MB is in use, then `note()`. `release()` (the swap) calls it again after dropping the render tree and images. No cache is dropped. Pitfall found on the way: the release thread's lambda captured the `ScriptRunner` (timers, module table, queues = the whole old script heap) and so kept it alive during its own GC (482 -> 374 MB freed only the Realm); the reference is a `var` cleared before collecting (482 -> 158 MB).

| NYT 40 s -> BBC, SerialGC, 512 MB | before | after |
|---|---|---|
| heap at retire GC | n/a | 482 -> 158 MB |
| BBC load line `low` | 227 MB | 135 MB (BBC's own live set here is ~150 MB, replay) |
| G1: BBC `low` | 159 MB | not re-measured (collector already prompt) |
Load times of the BBC replay: 4.6-7 s before and after (machine noise +-30%); the extra GC costs about 0.1-0.7 s on the release thread, not on the load.

Test: `PageRetireTest.leavingAPageCollectsItsGarbageWithoutHelp` (never calls `System.gc()` itself; fails without the fix). Expect on the tablet: no `memory: ... caches dropped` in the BBC-after-NYT step and `low` near the baseline BBC step.

---

# 2026-11-26: "low MB" climbs 4 -> 265 over a self-test run, and a 16 s GC stall (tablet/phone, build 03e9f89, 512 MB heap)

Run: Wikipedia, BBC, timeanddate, NYT (120 s), BBC, Wikipedia, MDN, Google x4, reCAPTCHA, YouTube. "low MB since the last load": 4, 47, 108, 146, 156, 259, 265. Step 6 (Wikipedia after BBC) took 16,254 ms (first shown at 15,188 ms): `51 GCs 16445 ms (101%), 50 blocking 16127 ms`, `memory: heap 489/512 MB, caches dropped, now heap 305/512 MB`, and BBC's `dotcom-ads.js` "slow script 28572 ms" running on after `scripts: stopped (navigating away)` (a script thread that waits for every allocation).

## The leak: `NoLayout.events` (a static) kept the last worker's realm and Page
Found with `MemSoak` + `RefPath` (SOAK_PATH=1, replay NYT -> BBC, 512 MB, 411 px wide):
```
static NoLayout.events : WindowApis$install$1$38 -> ..$host : DomBindings$Host -> Host.log : WorkerRunner$$Lambda
  -> arg$1 : WorkerRunner -> WorkerRunner.page : Page
```
`WindowApis.install` ends with `layout.events = object : ScriptLayoutEvents {...}` (scroll/resize/media-query delivery). A window has its own `PageLayout` bridge, but a worker's realm is installed with `DomBindings.install(realm, doc, NoLayout)` and `NoLayout` is one process-wide `object`: its `events` property really stored the listener. So the **last worker made anywhere** (a page's, or one inside an iframe: NYT's ad and pay frames, reCAPTCHA, BBC's blob worker) kept its host -> log lambda -> `WorkerRunner` -> `Page` (and through the page the document, render tree, scripts, parentPage chain, `FrameContext`s) reachable after the page was left and `release()`d. Each later page with a worker replaced the previous one, which is why the device's figure stepped up by about one page at a time: BBC (worker) stayed through timeanddate (low 108), NYT's frames' workers took over (146, 156 on BBC), BBC's again (259 on Wikipedia, 265 on MDN), instead of the 5-100 MB the pages need. Not found by the earlier NYT -> BBC replays because the NYT/BBC snapshots there were checked with `PageRetireTest`, whose pages have no workers.
Fix: `NoLayout.events` is a no-op property (never stores). Test: `PageLeakTest` (below); without the fix it fails with 11 of 156 references left (the last page's FrameContexts, frame Pages, Documents, Realms, and a frame worker's Realm).

Why the heap looked worse on the device than on the desktop: ART collects lazily and a retained page cannot be collected at all, so each retained ~100-260 MB page was permanent heap; the next page loaded into what was left (489/512 MB at Wikipedia), every allocation then waited for a blocking collection, and the layout thread (the only caller of `Memory.check`) got to run only after 15 s.

## Other paths checked, nothing found
Frames' Pages/FrameContexts/realms (same-origin and cross-origin, nested, removed, navigated twice, srcdoc, document.write'n blank frames), worker realms (URL, blob, in frames), MessagePorts handed to workers and frames, closures of one window stored in another (`parent.x = function`, `frame.registered` read by the parent), `Realm.foreignWork` (a frame calling a function of its parent that queues a timer there), 200 pending timers, intervals, rAF loops, a never-answered fetch, a MutationObserver: all collectable after navigation (`PageLeakTest`). `HttpClient` blob store drops the creating page's blobs (`dropOwner`). Not retained: the app's log ring (400 lines x <= 4000 chars, 1.6 MB at most), the self-test's own copy (`MAX_LOG_LINES` 6000, `MAX_STEP_LINES` 1500: about 5-10 MB while a run goes; it is the harness, not the browser), the profiler's samples (cleared per session, off above `Memory.PRESSURE`).

## The guard no longer waits for a layout
Before: `Memory.check(page)` ran only after a layout of that page, at 85% of the heap, at most every 5 s, and `System.gc()` ran on the layout thread. With a starved layout thread (every allocation waiting for a blocking GC) the first check came 15 s into the load.
Now `Memory` has a daemon watcher thread (`palladium-memwatch`, started with the first `Tab`, one look every 250 ms, `Memory.watchOnce`): over **80%** of the heap (`SOFT`), or when the runtime reports a **blocking GC** since the last look (`Profiler.gcStats`, ART's `art.gc.blocking-gc-count`, wired by the app) and the heap is over **50%**, it drops the caches of every tab's shown and loading page and the shared caches and collects (`memory: heap 420/512 MB (heap over 80%), caches dropped, now ...`). The scripts of those pages stop only if the heap is still over 85% after that (as before). `Memory.check` (after a layout) uses the same relief at 80%. At most one relief per 5 s. Tests: `MemoryWatchTest` (override of used/max, soft limit, still-full stops scripts, the blocking-GC trigger and its 50% floor, the layout path, the thread itself).
Not verified on ART: only the JVM. On the next device run the first signs should be a single `memory: ... caches dropped` line within about a second of a heap over 80%, never a profile line with tens of blocking GCs. With the leak gone the self-test's steps 5 and 6 should show no `memory:` line at all (the plan's checks say so).

## Numbers (desktop replays; `/tmp/claude-0/leak/path.sh`: MemSoak, `-Xmx512m`, 411x792, JS on, one Tab, NYT open 60 s; live set in MB after a forced GC, 3 s after each load)
| step | before (03e9f89) | after |
|---|---|---|
| 1 Wikipedia Cat | 63 | 64 |
| 2 BBC | 114 | 114 |
| 3 timeanddate | 46 | 46 |
| 4 NYT (60 s) | 293 | 308 (hydration progress at that second) |
| 5 BBC after NYT | **371** | **113** |
| 6 Wikipedia after BBC | **336** | **87** |
| 7 MDN | **304** | **53** |
| after the tab is closed | 306 | 56 |
Second round of the same seven pages with the fix: 88, 115, 42, 297, 112, 87, 52, closed 55: flat. A stale-Page search from every static (`SOAK_PATH=1`) finds `NoLayout.events -> ... -> Page` before and "none found" after. The same run at 1385 px (`/tmp/claude-0/soak/run.sh`, 7 sites): 84, 177, 48, 445 (NYT at the guard's ceiling), 441, 474, 430 before. Replays have no ad frames and BBC's replayed page makes no worker, so the unit test is what covers those; the NYT workers/frames path above was the replay's own retainer.

## Tests
`PageLeakTest` (engine): three heavy sites x 2 rounds in one `Tab`, each with a URL worker, a blob worker (revoked at once), a MessageChannel handed to the worker, same-origin and cross-origin frames with their own frames and workers, frames made, navigated and removed by script (srcdoc, blank + `document.write`, `src` change), closures crossing windows, a frame calling into its parent, timers, intervals, rAF, a hung fetch, a MutationObserver; after the tab moves to a plain page every Page, Document, RenderTree, FrameContext, frame Page/Document and every Realm (windows, frames, workers) must be collectable. `MemoryWatchTest` (above).

---

# 2026-11-26: smaller fixes of the same run
* **Worker from a revoked blob URL** (BBC: `new Worker(URL.createObjectURL(blob))`, `revokeObjectURL` on the next line; log: `workers: #1 script failed to load: Failed to fetch a blob URL that does not exist or was revoked`). The script was fetched later on the pool, after the revoke. A `blob:` URL is now resolved to its bytes when the `Worker` is constructed (`WorkerSet.create` -> `WorkerRunner.blobResponse`, dropped once the script is in), as in Chrome. Same rule at the call for `importScripts(blob:)`, `fetch(blob:)` (resolved in `prepare`, on the script thread) and async `XMLHttpRequest.send` (`__net.blobRead`). Tests: `WorkersTest.aWorkerFromAnAlreadyRevokedBlobUrlStillStarts` (classic and module), `fetchAndImportScriptsOfABlobUrlResolveAtTheCall`.
* **`navigator.serviceWorker`** (NYT's pay.google.com frame: "Cannot read properties of undefined (reading 'getRegistration')"): a `ServiceWorkerContainer` (an `EventTarget`) as Chrome has it with no registered workers: `getRegistration()` -> undefined, `getRegistrations()` -> [], `register()` rejects with a `NotSupportedError` DOMException, `ready` never settles, `controller` null (`platform-prelude.js`, installed by `ScriptRunner.installWindow` once `navigator` exists). Replays of Wikipedia, BBC, NYT and MDN (before/after): script error, unhandled-rejection and `workers:` counts identical (BBC 0/4, MDN 0/0, NYT 4/2, Wikipedia 0/0); the NYT and MDN bundles mention `serviceWorker` and their logs did not change. Test: `PlatformPreludeTest.navigatorServiceWorkerWithoutRegistrations`.

---

# 2026-11-26 (later): step 6 still stalled on the phone with the leak fixed (build 7588e93): 57 blocking GCs, 19.7 s

Device log (steps 5 and 6): `16 GCs, 11 blocking 3235 ms` on BBC after NYT; Wikipedia after BBC `57 GCs 19723 ms, 57 blocking`, only 259 MB allocated, heap 280-330 MB (not full); old BBC's frames logged `scripts: stopped (navigating away)` at +17.5 s, the main page at +0.

## Root cause: the engine asked for the collections itself, one per frame, twice
`System.gc()` has three call sites, all in `Memory`. `Page.retire()` starts a release thread that ends with `Memory.collectAfterRetire()` (one `System.gc()` when more than 96 MB is in use), and **every frame page is a `Page`**, so each frame's `retire()` started one too; `release()` (the swap, and `FrameSet.releaseAll`) called `retire()` again, a second thread and a second collection per page. BBC leaves about ten frames (ad frames, nested ones): measured on the desktop, leaving a page with 10 frames made **33 explicit collections** (`PageLeaveTest` on the old code: expected 1, was 33). On ART an explicit GC is a blocking GC (it is what `art.gc.blocking-gc-count` counts), about 350 ms at 300 MB, and they queue behind each other: 57 x 346 ms = 19.7 s, the whole load, with the heap never full. The watcher then made it worse: it saw the blocking count rise (its own and the retire threads' collections) with the heap above 50% and started reliefs of its own (`a blocking GC at 283 MB`).
The late frame stops: a frame whose document was still being fetched, parsed and scripted when the page was left (`FrameContext.runLoad`, scripts run inside `loadResponse`) was not reachable from `FrameContext.close` (its `page` is only set at `install`), so its scripts ran on until the load returned and noticed `closed` (the log lines for frames 2 and 6 at +17.5 s, right when the GCs let the load finish). Starved of CPU by the GC queue, that took 17 s.

## Fixes
* One collection per page left: `collectAfterRetire` only for a top-level page (`frameContext == null`); `Page.retire()` is idempotent (`release()` after `retire()` does nothing twice; the collection that release used to run after dropping the tree is gone: that garbage goes with the next natural GC).
* `Memory.collect()` is the only `System.gc()`: one at a time, not within 3 s (`gcCooldownMs`) of the end of the previous one, and it re-reads the runtime's blocking-GC counter afterwards, so the watcher never reacts to a collection the engine made. Reliefs count their cooldown from their end, are single-flight and skip while a collection runs.
* The watcher's blocking-GC trigger needs the heap above 70% (`BLOCKING_GC_FROM`, was 50%).
* `FrameContext.markClosed()` shuts down the document that is still loading (`inFlight`) at once, so all frames stop when the navigation starts.
* Tests: `PageLeaveTest` (a page with 8 frames and a nested pair: exactly one explicit collection (`Memory.explicitGcs`) and every frame's `scripts: stopped (navigating away)`; a frame blocked on a script that never answers is stopped within 3 s of the navigation), `MemoryWatchTest` (70% floor), `PageRetireTest` (cooldown off).
Not verified on ART.

## 2026-12-20 — CSS allocation and peak heap measurement

The S24 run of a75c939 recorded 16 style passes during the NYT load. The memory guard later saw 492 of 512 MB in use. The report showed 398 MB because it sampled step boundaries. Plan 2026-12-20a also samples during each step and includes guard readings in the observed maximum. The end column remains separate. Samples can miss short spikes.

StyleEngine reuses immutable cascade matches for up to 4,096 declarations per engine, compares primitive sort keys, and resolves keywords in the expansion map. Each element still resolves variables and inheritance independently. CascadeReuseTest covers ordering and inheritance.

A synthetic Temurin 17 run measured current-thread allocation with ThreadMXBean across 16 style passes on 1,000 articles (5,004 elements, 53 rules, parsing excluded). With shared styles the last warm round fell from 24.88 to 22.45 MiB. With distinct inline left margins per article it fell from 605.99 to 463.50 MiB. The color checksum was unchanged. These numbers measure cumulative allocation. Compare guard events, GC time and screenshots on NYT and BBC after NYT on the same phone before drawing conclusions about Android memory pressure.

## 2026-12-20 — Offline article list v1

Phone self-test step 19 loads an in-memory document at `about:selftest-memory`. No request handler, disk file or network listener is installed. The plan supplies the document for that one navigation. Entering the address or reloading it uses the ordinary blank about page.

The fixture renders 600 article cards with mixed classes and inline margins. Four alternating compact and regular layouts must produce repeatable heights before the title and status strip read `Memory v1: 600 articles, 4 passes`. The initial and final paints may add layout work. Treat a missing marker as incomplete, even if the navigation succeeded.

Compare the same device, viewport, settings and fixture version across runs. Record peak sampled heap, end heap, cache drops, load time, and allocation and GC metrics where the profiler emits them. Heap readings include the whole process and the prior page's retirement. The peak can miss short spikes. This isolates repeatable DOM and CSS work from live ads and network variability. Keep step 4 for actual NYT behavior.

### First S24 offline baseline, 2026-12-22

Build 98fb4b3 completed v1 at 411 CSS px. Both screenshots and the title confirmed 600 articles and four passes. The log showed 250 ms overall with 105 ms in four forced layouts, 97 MB observed peak and 88 MB at the end. No load profile was emitted for this fast step. Use these figures as a single-run baseline only.

## 2026-12-29 — BBC layout allocation and page release

On the S24, the first BBC visit ended at 208 MB on 34262c0 and 205 MB on 66af113. BBC after NYT ended at 227 and 380 MB respectively. The NYT visits differed substantially. Script time was 130 versus 2,336 ms and observed peak heap was 233 versus 394 MB. Later heap readings cover the whole process, including other tabs if present, and depend on when ART collects. The readings warrant follow-up after navigation. They cannot identify a retaining path.

A desktop trial compared those same engine builds on an offline BBC capture at 411 × 785 CSS px and a device pixel ratio of 3.5. Each build ran in a separate HotSpot JVM with a 256 MiB heap and Serial GC. The harness used the same HTTP client across eight visits, forced six layouts and paints per visit, retired each Page, waited for script detachment, released the Page, and measured after forced GC. The offline article fixture ran in the same harness as a control. Numbers below are medians from rounds 4–8.

| Fixture and measurement | 34262c0 | 66af113 |
|---|---:|---:|
| BBC active heap after GC | 13.82 MiB | 13.82 MiB |
| BBC heap after release and GC | 11.16 MiB | 10.35 MiB |
| BBC allocation per layout and paint | 6.92 MiB | 7.81 MiB |
| Offline fixture heap after release and GC | 14.54 MiB | 14.22 MiB |
| Offline fixture allocation per layout and paint | 11.43 MiB | 11.47 MiB |

Every weak reference to a released top-level Page or RenderTree cleared by the first measurement after its release. Both BBC runs repeatedly returned to about 8 MiB. The additional 0.89 MiB of main-thread allocation per warm BBC layout and paint did not show up as a larger live heap in this trial. The static BBC capture had no scripts or live ads. The harness exercised the engine's Page lifecycle directly. Android tab ownership, live-site workload and ART collection behavior remain unverified by this trial.

Shared compiled JavaScript held earlier realms' shape trees through property caches even after the Page and Realm became collectable. The site now compares independent shape identities and gets the existing transition from the receiver's live shape when adding a property. The engine's pressure relief already clears the compiled script cache. A regression keeps the compiled script cached and checks that the old shape tree can still be collected.

A delayed meta refresh is cancelled when a new document load begins or the tab closes. The timer checks the page ID and navigation generation before dispatching. Media hit testing returns the control hit directly to its caller so the last hit cannot hold a document through a process-wide field. The Android self-test keeps weak references to prior Pages, Documents, and existing window realms at step boundaries.
