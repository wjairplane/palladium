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
