# ES modules: running notes

Branch `claude/vibrant-pascal-rjo805`. Goal: full ECMAScript module support in the JS engine and the page loader (see the brief in git history / README "Module scripts").
Hand-over file: keep it current at every commit.

## State
- [x] Step 1 syntax: parser handles named/default/namespace imports, `export * [as ns] from`, `export {a as b} from`, string-literal names, import attributes (only `type` is read; json/css fail at link with a SyntaxError: out of scope), `import.meta` (module only), early errors (duplicate exports, undeclared export locals, import/declaration clashes, import/export not at top level).
- [x] Engine core (steps 3, 4, 6 at engine level): `js/ModuleGraph.kt` has `ModuleRecord`, `ModuleNamespace` (exotic), `ModuleSystem` (per realm: map, resolveExport, link, evaluate with the spec's async-module algorithm, import.meta, dynamic import) and the `ModuleHost` interface (resolve, baseUrl, loadGraph). `js/SyncModuleLoader.kt` = synchronous host for tests and `JsRun`. `js/ImportMap.kt` = import maps + specifier resolution (tested at engine level only so far).
- [x] Differential fixtures: `engine/src/test/resources/js/modgraph/<case>/main.mjs` + `expected.txt` (made with `node main.mjs` in the case dir), run by `ModuleGraphTest`. Cases: basic, live, cycle, order, star, errors, dynamic, tla.
- [ ] Page loader (step 2/4/5/7 at page level): ScriptRunner still has the old "legacy / needs graph" logic, to be replaced by a real graph loader. Three `ModuleScriptsTest` tests describe that old behaviour and are expected to fail until then.
- [ ] README JavaScript section, jsbench before/after, real-page LoadProfile runs.

## Design
- Module bindings: every top-level binding of a module lives in the module's environment `Scope` (all "captured", slot per name), so access is `LOAD_SCOPE` like a closure variable. Imports are `Op.LOAD_IMPORT hops slot name`: the slot holds an `ImportRef(exporterScope, slot)` (live view, TDZ checked on the exporter's slot) or, for namespaces, the namespace object itself. `import * as ns` bindings are declared `const` (no ImportRef). The old `ImportBinding` checks in LOAD_REG/LOAD_SCOPE were removed (VM.loop got smaller).
- `ModuleInfo` (shared compiled data, no realm): requests, imports, localExports (`exports`), indirectExports, starExports, topLevelAwait, `init` (hoisted function declarations as separate code, run at link so cycles can call them), `unsupported`.
- Module body with top-level await is compiled as an async code (`isAsync`), run by `VM.runModuleBody` which returns the completion promise.
- Environments are created at the start of linking (pre-order) so cyclic importers can point at an exporter's slots before it is initialised.
