# test262 conformance: running notes

Branch `claude/vibrant-pascal-rjo805`. Why: Google's anti-bot script diverges in our engine at a point nobody could pin down; general
correctness against the official ECMAScript suite is the honest way to find such places, and it helps every site. Hand-over file: keep it
current at every commit.

## How to run
test262 is **not** in the repo. Clone it next to it, at the pinned commit (`desktop/test262/COMMIT`):

    git clone https://github.com/tc39/test262 /home/user/test262 && git -C /home/user/test262 checkout $(cat desktop/test262/COMMIT)
    ./gradlew :desktop:installDist
    desktop/scripts/test262.sh [--root /home/user/test262] [--jobs 4] [--timeout 5000] [--out results.tsv] [--summary summary.txt] [path-prefix ...]
    # or: ./gradlew :desktop:test262 -Pt262="--root /home/user/test262 --jobs 4 built-ins/Array"

`desktop/src/main/kotlin/app/palladium/desktop/Test262.kt` is the runner. Paths are relative to `<root>/test` (a directory or one file).
* **Isolation.** The driver starts `--jobs` child JVMs (`--worker`); each reads test paths from stdin and answers one line per test. A hung or
  crashed test costs one restart (`timeout` = hard 2x timeout + 10 s without an answer, `crash` = worker died or an engine fault `EngineFault`).
  Every test runs in a fresh `Realm`, in sloppy and in strict mode (`"use strict";` prepended to harness + test, as the official harness
  does) unless the flags say `onlyStrict`/`noStrict`/`raw`/`module`. The per-test budget is `Realm.setBudget` (default 10 s, CI uses 5 s).
* **Harness.** `assert.js`, `sta.js`, `doneprintHandle.js` (async), plus `includes`. `$262` has `createRealm`, `evalScript`,
  `detachArrayBuffer`, `gc` (no-op), `global`; no `agent` (Atomics is skipped). `print` is captured; an async test must print
  `Test262:AsyncTestComplete`. Modules are loaded from disk with `SyncModuleLoader`; scripts get the same loader so `import()` works.
* **Negative tests.** `phase: parse` runs `Realm.checkScriptSyntax` (compile only, nothing executes); modules track parse/link/evaluate stages.
* **Output.** `--out` writes `status<TAB>path<TAB>message` (pass/fail/timeout/crash/skip); `--summary` the pass rate per directory;
  `--write-expect f` the failing paths; `--expect f` compares and exits 1 on a **regression** (a test that is not in the file fails now) and
  prints newly passing ones; `--sample N` runs every Nth test (hash of the path) for CI; `--list-skips`.
* **Skipped (not counted):** directories `intl402/`, `staging/`, `harness/`, `built-ins/{Temporal,ShadowRealm,Atomics,SharedArrayBuffer}/`,
  `language/import/` (import attributes), source-phase imports, `annexB/.../legacy-accessors`; features SharedArrayBuffer, Atomics,
  Temporal, ShadowRealm, decorators, IsHTMLDDA, tail-call-optimization, host-gc-required, import-defer, source-phase-imports,
  json-modules, explicit-resource-management, immutable-arraybuffer, canonical-tz, legacy-regexp, Intl.*, cleanupSome, and proposals below
  stage 4 (await-dictionary / Promise.allKeyed, joint-iteration / Iterator.zip, iterator-chunking, iterator-includes, iterator-join,
  error-stack-accessor); flags CanBlockIsFalse/True. 11,781 of 53,801 tests. `--list-skips` prints the counts.
* **CI** (`.github/workflows/build.yml`, step "test262 regression check"): clones test262 at `desktop/test262/COMMIT`, runs the 1-in-10 sample with
  3 jobs and fails on a test that is not in `desktop/test262/expectations.txt`. About 40-60 s. After fixing things regenerate it:
  `desktop/scripts/test262.sh --write-expect desktop/test262/expectations.txt` (full run, about 2.5 min on 4 cores) and commit it together with
  `desktop/test262/summary.txt`.
* `desktop/test262/baseline-2026-11-27.txt` is the first run (86.9%); `desktop/test262/summary.txt` the current one.

## Results
Pinned commit `4db99ac4` (24 Nov 2026), 42,020 tests run (same skip set for both columns: the baseline is re-counted over the tests that are
not skipped now; the committed baseline file counts 42,370 because the later skips were not yet in place).

| area | before | after |
|---|---|---|
| **overall** | 36,802 / 42,020 = 87.6% | 40,726 / 42,020 = **96.9%** |
| language/* | 87.0% | 97.1% |
| built-ins/* | 89.4% | 96.8% |
| annexB/* | 68.6% | 94.6% |

Selected (before -> after): language/block-scope 33% -> 100%, language/expressions 88% -> 98%, language/statements 89% -> 98%,
language/literals 60% -> 93%, language/identifiers 66% -> 93%, annexB/language 64% -> 93%, built-ins/RegExp 62% -> 85%, built-ins/Array 91% -> 95%, built-ins/TypedArray 84% -> 98% (resizable buffers), built-ins/Uint8Array 12% -> 100%,
built-ins/Function 90% -> 98%, built-ins/Date 95% -> 99.8%, built-ins/Map/WeakMap 87/82% -> 100/99%, built-ins/DataView 80% -> 88%,
built-ins/Iterator 84% -> 91%, built-ins/String 97% -> 99.6%, Array.fromAsync 0 -> 55 of 56.

## What was fixed (by batch; each is one commit)
1. **Parser early errors** (about 2,000 negative tests): `let`/`const`/`class`/function redeclarations in scripts, function bodies, blocks, switch,
   catch, for heads (they were silently accepted before); `"use strict"` with non-simple parameters; duplicate parameters (non-simple, arrows,
   methods); `eval`/`arguments`/reserved words as strict bindings; `await`/`yield` as identifiers in async, generator, static-block and module code
   and escaped keywords as identifiers; `break`/`continue`/labels; function/class/let declarations in statement position and labelled
   functions in loop bodies; `delete this.#x`; `super` and `new.target` where they are not allowed (also in direct eval, through `EvalCtx`);
   `arguments` in class field initialisers and static blocks; undeclared private names, duplicate private names, `#constructor`;
   `constructor`/`prototype` member rules; destructuring-target errors (`[...a,] =`, `{...a, b} =`, strict `eval`); regexp literal syntax
   (validated while parsing, `RegexEngine.validate`).
2. **Semantics:** parameter TDZ for non-simple parameter lists (`f(a = b, b)`); async-generator `yield*` awaits through the generator driver
   (it drained the microtask queue synchronously with `awaitSync` before: a real ordering bug); Annex B block-function hoisting skips names a
   lexical declaration around it uses (and does not hoist generators/async functions); `Function.prototype.caller/arguments`, `%ThrowTypeError%`,
   strict `arguments.callee`; Array methods honour `Array.prototype[i]` through holes, species creation (own `constructor`, other realms' `Array`),
   non-writable length; cross-realm `GetPrototypeFromConstructor`; String methods only call `@@replace` etc. on objects; Date setters read the time
   value before coercing; DataView/TypedArray detached-buffer ordering and crashes; Iterator helpers validate before reading `next` and close the
   iterator on failed validation; `Array.fromAsync` per spec; `Map/WeakMap.prototype.getOrInsert(Computed)`, `Error.isError`.
3. **RegExp engine** (`RegexEngine.kt`): java.util.regex translation replaced by an own backtracking matcher over UTF-16. Fixes real bugs: without
   `u`, `.`/classes were code points (`/^.$/.test('😀')` was true), captures were not reset per iteration (`/(?:(a)|b)*/.exec('ab')`), forward
   references, `(a*)*`, case folding for `iu`, empty matches. Adds duplicate named groups, `(?i:...)` modifiers, `v`-flag set syntax
   (`&&`, `--`, `\q{}`), Annex B syntax, all early errors, `d` indices incl. `groups`. `RegExp.prototype[@@split/@@matchAll/@@search]`, the
   constructor and `compile` follow the spec (species, `lastIndex` writes that throw). `RStar` runs single-character loops without recursion;
   the search skips start positions by a literal first character or first class, and `^` patterns try only index 0.
4. **New built-ins (ES2025/26):** resizable `ArrayBuffer` (`resize`, `maxByteLength`, `transfer`, length-tracking views), `Float16Array`,
   `Math.f16round`, `DataView` float16, `Uint8Array` base64/hex, `Math.sumPrecise`, `RegExp.escape`; accessor functions are named `get x`/`set x`.

## Remaining big gaps (failing tests, after)
* **\p{...} property escapes** (about 375 + 40 in unicodeSets): need Unicode data newer than the JDK's (Unicode 15 on JDK 21; the suite is on 17),
  Script_Extensions (we use Script), and properties of strings (`RGI_Emoji`...). Only data tables can fix this.
* Still missing new built-ins: `Iterator.concat` (37 tests), JSON.parse source text access (`JSON.rawJSON`, reviver `context`).
  Resizable `ArrayBuffer` works (length-tracking typed arrays and DataViews); about 30 tests on callbacks that shrink a buffer mid-iteration
  still differ.
* **Direct eval inside parameter lists** (`eval("var arguments")` rules, `language/eval-code/direct`: about 146) and **`with` reference
  semantics** for compound assignment (the binding is resolved once; `language/expressions/{assignment,compound-assignment}` about 100).
* **Mapped `arguments` objects** (`arguments[0] = x` does not write the parameter and vice versa; about 130): the VM keeps parameters in registers.
* `Object.defineProperty` corner cases on arrays and `arguments` (about 45), `Array` methods with array-likes of length 2^32 and over (timeouts),
  `Error.prototype.stack` accessor (proposal, skipped), dynamic `import()` from eval code (referrer), `__proto__` duplicates in object literals,
  escapes in identifiers (`\u{...}` ID_Start data), numeric separator corner cases, `String.prototype.localeCompare`/special casing.

## Speed
`JsBench` (desktop/scripts/jsbench.sh, 1 GB heap, interleaved with the commit before this work, two rounds each): geometric mean time ratio 1.01
and 1.07 (noise on this container is +-7%); regex tokenizer 0.62-1.0 (faster), compile of a real bundle 0.97-1.34 (noise; allocation +4%:
the redeclaration checks make a map only for lists that declare something lexical). `VmMethodSizeTest` unchanged (the VM loop did not grow).
