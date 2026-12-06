# ES modules: running notes

Branch `claude/vibrant-pascal-rjo805`. Goal: full ECMAScript module support in the JS engine and the page loader (see the brief in git history / README "Module scripts").
Hand-over file: keep it current at every commit.

## State
- [x] Step 1 syntax: parser handles named/default/namespace imports, `export * [as ns] from`, `export {a as b} from`, string-literal names, import attributes (only `type` is read; json/css fail at link with a SyntaxError: out of scope), `import.meta` (module only), early errors (duplicate exports, undeclared export locals, import/declaration clashes, import/export not at top level).
- [x] Engine core (steps 3, 4, 6 at engine level): `js/ModuleGraph.kt` has `ModuleRecord`, `ModuleNamespace` (exotic), `ModuleSystem` (per realm: map, resolveExport, link, evaluate with the spec's async-module algorithm, import.meta, dynamic import) and the `ModuleHost` interface (resolve, baseUrl, loadGraph). `js/SyncModuleLoader.kt` = synchronous host for tests and `JsRun`. `js/ImportMap.kt` = import maps + specifier resolution (tested at engine level only so far).
- [x] Differential fixtures: `engine/src/test/resources/js/modgraph/<case>/main.mjs` + `expected.txt` (made with `node main.mjs` in the case dir), run by `ModuleGraphTest`. Cases: basic, live, cycle, order, star, errors, dynamic, tla.
- [x] Page loader (`page/ScriptRunner.kt`, "module scripts" section): `requestModule` (one CompletableFuture per URL in `modFetches`, fetch + `Modules.compile` on the fetch pool, imports requested as soon as a module compiles), `buildGraph` (script thread: records into the realm's module map, resolves with the import map), `runModuleScript` (static, inline, inserted), `whenGraphReady` + `pendingImports`/`importReady`/`pumpImports` (import() and inserted modules never block the script thread; a deterministic page waits in `drainDynamicDeterministic` and after DOMContentLoaded), `moduleHost` (ModuleHost for the realm), import maps (`readImportMap`, `lateImportMap`), `<link rel=modulepreload>` prefetch. The old legacy/nomodule fallback is gone: `nomodule` scripts are skipped and not fetched.
- [x] Page tests: `ModuleScriptsTest` (graph order, live bindings and cycles, ordering vs classic/defer/async, failures, missing export, import maps, dynamic import, TLA, modulepreload, CORS/MIME as before).
- [x] README JavaScript section updated.
- [x] Measurements (this container, HotSpot 21, noisy): `jsbench.sh` base fb98dc2 vs this branch, two interleaved runs: geometric mean time ratio 1.00 and 1.03 (per-case swings of +-15% both ways, e.g. "compile bundle" 1.25 then 1.01); allocation identical. `VmMethodSizeTest` green (the removed ImportBinding checks freed bytes in VM.loop). Real pages, replayed snapshots (SNAP in /tmp/claude-0/snap2 for MDN and NYT, recorded with this build; BBC/Wikipedia from the earlier snapshots), base fb98dc2 -> new:
  - MDN JavaScript docs: base 5 run (4 modules) + 1 module skipped (needs imports), 0 errors, scripts 804/930 ms -> 6 run (5 modules, 5 module files), 1 error (unhandled rejection `document.createTreeWalker is not a function`, a DOM gap), scripts 628/681 ms.
  - NYT home: base 46 run, 9 module scripts skipped (module imports), 6 errors, scripts 6.6/6.8 s -> 51 run (4 modules, 167 module files), 9-10 errors, scripts 8.1/8.7 s (more code runs now). New errors are unmasked gaps, not module faults: `customElements is not defined`, `new URL("sveltekit-internal://")` Invalid URL, plus `_state`/`apply` TypeErrors inside NYT's own bundles (not diagnosed). The base's "dynamic import is not supported" rejection is gone.
  - BBC News: 67 run (1 module), 0 errors, scripts 7.8/9.1 s -> 7.8/8.0 s (same).
  - Wikipedia Cat: 12 run, 0 errors, scripts 2.26 s -> 2.39-2.49 s in two runs that happened to draw a CentralNotice banner (random: a later new,base,new,base run gave 13 found for new/new/base and 14 for one base run, so the banner draw is not caused by this change).
- `:app:assemblePreview` cannot be built in this container (no Android SDK); app code does not reference any removed API (grep).

## Design
- Module bindings: every top-level binding of a module lives in the module's environment `Scope` (all "captured", slot per name), so access is `LOAD_SCOPE` like a closure variable. Imports are `Op.LOAD_IMPORT hops slot name`: the slot holds an `ImportRef(exporterScope, slot)` (live view, TDZ checked on the exporter's slot) or, for namespaces, the namespace object itself. `import * as ns` bindings are declared `const` (no ImportRef). The old `ImportBinding` checks in LOAD_REG/LOAD_SCOPE were removed (VM.loop got smaller).
- `ModuleInfo` (shared compiled data, no realm): requests, imports, localExports (`exports`), indirectExports, starExports, topLevelAwait, `init` (hoisted function declarations as separate code, run at link so cycles can call them), `unsupported`.
- Module body with top-level await is compiled as an async code (`isAsync`), run by `VM.runModuleBody` which returns the completion promise.
- Environments are created at the start of linking (pre-order) so cyclic importers can point at an exporter's slots before it is initialised.

## Known gaps / simplifications
- JSON/CSS modules: the importer fails at link with a SyntaxError.
- Failures of fetches are cached for the page (spec behaviour); a transient failure stays failed until reload.
- A root module with a syntax error fires `load` after the report (as before); any failure deeper in the graph fires `error`.
- Modules inserted by script run in the same queue as inserted classic scripts (insertion order for `async=false`, arrival order otherwise).
- Import maps: first one in the document wins, read before any module request; no `integrity`.
- Parsing on the fetch pool thread falls back to the script thread on StackOverflowError.
