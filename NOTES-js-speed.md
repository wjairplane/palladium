# JS engine speed work: running notes

Branch `claude/vibrant-pascal-rjo805`. Goal: >= 2x less script time on real pages, big cut in bytes allocated, no behaviour change.
This file is the hand-over: read it first, keep it current at every commit.

## Measurement setup (all on the 4-core container, HotSpot JDK 21; device numbers are NOT measured here)
- Snapshots (recorded once with `SNAP=<root>/<site> ... LoadProfile <url> 1385`, replayed offline afterwards):
  `/tmp/claude-0/snap/{bbc,wiki,guardian,react}` (bbc.com/news, en.m.wikipedia.org/wiki/Cat, theguardian.com/international, react.dev). All four load from this container.
  If `/tmp` is gone, re-record: `SNAP=/tmp/claude-0/snap/bbc PROFILE_ENGINE=1 java -Xmx2g -cp "desktop/build/install/desktop/lib/*" app.palladium.desktop.LoadProfile https://www.bbc.com/news 1385 2`.
- `desktop/scripts/pagebench.sh <snap-root> [runs] [site...]`: replays and prints one line per run (script ms, forced-layout ms, longest callbacks, MB allocated by the script thread, GCs, errors). `LIB=<dir>` runs another build (A/B).
- `JsBench [filter] [--out f]` / `JsBench --compare before.txt after.txt`: micro + page-shaped cases, best of N, ms and MB per case.
- Opcode histogram: set `OP_PROFILE = true` in `Op.kt` (compile-time const, false when committed), rebuild, run LoadProfile; the histogram, call kinds, native call counts and property-hit depths print at exit.
- JFR: `java -XX:StartFlightRecording=filename=x.jfr,settings=profile ... LoadProfile`, then `jfr print --events jdk.ObjectAllocationSample` / `jdk.ExecutionSample` (aggregate by top frame).
- Run-to-run noise on this machine: about +-7% on page script time, up to +-20% on short JsBench cases. Compare by repeating.

## Baseline (commit 450a74e), before any optimisation
BBC replay: scripts 9.2-9.8 s (forced layouts ~1 s), longest callbacks 2.0 / 1.3 / 1.1 s, 2.2 GB allocated on the script thread, ~25 GCs.
Opcode mix (BBC): 158 M ops; LOAD_REG 18.8%, STORE_REG 8.2%, DUP 6.1%, POP 5.5%, JUMP_FALSE 5.2%, GET_PROP 4.9%, CALL 4.7%, LOAD_SCOPE 4.6%, LOAD_ARG 4.4%.
3.8 M closure calls (1.66 args each), 3.6 M native calls (1.9 M of them `charCodeAt`, 0.5 M `Array.isArray`, 0.44 M `toString`).
Property gets: 4.95 M own hits, 0.73 M one level up the prototype chain, 0.2 M misses.
Allocation by class (JFR, script thread): Object[] 669 MB, Double 298 MB, byte[] 269 MB, Prop 87, LinkedHashMap$Entry 73, Scope 67, LinkedHashMap 56, Closure 51, Frame 45, Handler 36.
Top sites: args array per call 107 MB, `emptyArray()` in `release` 94 MB (Kotlin's emptyArray allocates), frames made outside the call fast path 128 MB, PUSH_INT boxing 71 MB, bit-op boxing 74 MB, Scope + slots copy 120 MB.


## Design as built

**Shapes** (`Shape.kt`, `Objects.kt`): `JSObject` has `shape` + `slots: Array<Prop?>` (+ `dict` for dictionary mode). A Shape is the ordered key list (keys array copied per shape, <= 128 names) with
a lazily built key->slot table above 8 names; transitions per name (one-entry fast slot, then a HashMap; <= 256 children, root <= 4096). The root is per realm (`Realm.emptyShape`);
objects made by native code start on the static `Shape.EMPTY` and move to the *current realm's* tree on the first added name (the builtins are made with the realm entered, see `Realm.init`),
no current realm -> dictionary. Values stay in `Prop` objects (shared by reference with `getOwnProperty` callers), so attribute/accessor changes need no shape change.
Dictionary mode (`Shape.DICT`, LinkedHashMap) for: index-like names, > 128 names, too many transitions, exotic classes whose lookups are overridden (`init { toDict() }` in
JSProxy, JSTypedArray, StorageObj, ComputedStyleObj, StyleObj, DatasetObj; **a new JSObject subclass that overrides get/getOwnProperty/set must do the same**). Delete: last name -> parent shape,
otherwise rebuilt from the root without the name (`Shape.without`), so a page that deletes from String.prototype (BBC does) keeps shapes. Order: insertion order, `ownKeys` sorts integer names first as before.
`-Dpalladium.js.noshapes=true` (gradle `-Pnoshapes`): every object in dictionary mode, no caches: the reference path.

**Inline caches** (`PropCache.kt`, VM `getPropIC/setPropIC/defineIC`): per site an immutable chain (<= 4) of `PropIC` entries in `FunctionCode.ics` (so they are shared by every closure and realm
using the code). Entries hold only Shapes (no JS objects, no realm), so the shared compiled-script cache keeps no page alive, and another realm's objects never match (their shapes come from
another tree). Replacing a chain is one reference write, so pages on other threads sharing the code are safe. Get: receiver shape (own hit), or receiver shape + up to 3 prototype shapes
(prototype hit; the proto link is read on each use, so setPrototypeOf is caught), or "absent on the whole chain" (undefined). Accessors are called from the entry; data/accessor kind is read
from the live Prop each time. Set: existing own writable data property (Prop flags checked each time), or add-transition (receiver extensible, chain shapes unchanged, chain ends in null, so
no setter/read-only property can intervene). DEFINE_PROP of object literals caches the add-transition. Entries are keyed by receiver shape *and* chain (two classes' constructors both start
from an empty object). Never cached: `length` and index-like names (arrays and strings synthesise them), dictionary objects. Primitive receivers (string, number) start the chain at their
prototype. New ops: `GET_METHOD` (replaces DUP/GET_PROP/SWAP), `GET_LENGTH` (arrays and strings answer directly).

**Calls**: `CALL` copies the arguments from the caller's operand stack into the callee's pooled `argBuf` (no array per call); `Frame.argc` says how many are real; `VM.call` keeps this
out of `loop` (HotSpot does not JIT methods over 8000 bytecode bytes: `loop` is ~7.6 KB, keep it under; check with `javap -c -p`).

## Measurements (this container: 4 cores, HotSpot JDK 21; device numbers NOT measured)

JsBench, fixed 1 GB heap + parallel GC (`desktop/scripts/jsbench.sh`), median of 3 runs each, base = 450a74e engine with the same JsBench, new = this branch:

| case | ms base | ms new | ratio | MB base | MB new |
|---|---|---|---|---|---|
| calls (fib 25) | 46 | 29 | 0.63 | 28.7 | 8.4 |
| method calls | 153 | 162 | 1.06 | 77.8 | 41.2 |
| property access (script-level globals) | 311 | 327 | 1.05 | 183 | 137 |
| array loops | 211 | 164 | 0.78 | 295 | 103 |
| string building | 178 | 178 | 1.00 | 1007 | 1007 |
| numbers to strings | 243 | 227 | 0.93 | 417 | 385 |
| closures | 166 | 139 | 0.84 | 89.5 | 64.3 |
| arguments and spread | 139 | 139 | 1.00 | 204 | 174 |
| react render | 215 | 172 | 0.80 | 367 | 213 |
| styled hash | 211 | 151 | 0.72 | 154 | 128 |
| switch and finally | 218 | 219 | 1.00 | 306 | 220 |
| classes and getters | 202 | 146 | 0.72 | 313 | 107 |
| dom walk | 59 | 67 | 1.14 (noise) | 23.2 | 9.9 |
| json | 57 | 55 | 0.96 | 129 | 117 |
| regex tokenizer | 44 | 30 | 0.68 | 51 | 39.6 |
| compile synthetic / bundle | 37 / 229 | 36 / 266 | noise (4 interleaved runs: 247-305 vs 241-304) | 29 / 158 | 28 / 146 |
| geometric mean | | | 0.89 (1.12x) | | |

Real pages (replayed snapshots, interleaved A/B; "scripts" = the `load:` line's scripts time; MB = bytes allocated on the script thread from the profile header):

| page | scripts base -> new | longest callbacks base -> new | MB allocated |
|---|---|---|---|
| BBC News | 8.7 / 8.7 / 9.4 s -> 8.7 / 8.6 / 8.2 s | biggest 1.8-2.1 s -> 1.4-1.5 s; second 1.1 -> 1.1 | 2214 -> 1632 |
| BBC News, `PROFILE_THROTTLE=3` | both reach the 16 s deadline | 4.3 / 2.9 / 2.5 s -> 3.9 / 2.4 / 2.1 s (second pair 4.6 / 3.0 / 2.6 -> 3.9 / 2.9 / 2.1) | 1751-1790 -> 1319-1373 |
| BBC, C1-only JIT (`-XX:TieredStopAtLevel=1`, steady, closest to a plain JIT) | 8.1-8.2 s -> 8.0-8.1 s | 1.2 -> 1.2 | 2230 -> 1710 |
| Wikipedia Cat | 4.7 / 4.7 / 4.2 -> 4.5 / 4.3 / 4.3 s | | 727 -> 720 (layout, not JS) |
| Guardian | 1.7 -> 1.7 s (the replay ends early) | | 280-297 -> 278-338 |
| react.dev | 3.25 / 3.05 / 3.57 -> 3.07 / 2.98 / 3.06 s | | 419 -> 341 |

**The 2x target was not reached.** What was reached: 10-25% less time in the long JS callbacks of a script-heavy page and 25-65% fewer bytes allocated on this JVM; 1.3-1.5x on object-, class- and call-heavy micro workloads. Whole-load script time moved 0-10%.
BBC: ops 158 M -> 113-122 M (peephole), property-get cache hit rate 94%, closure calls and `new` allocate no argument arrays or frames.

Why the page time moved so little here (measured): (1) HotSpot deoptimises VM.loop about ten times during the BBC load (`-XX:+PrintCompilation`: "made not entrant"; each C2 recompile of the 8 KB method takes about a second), so much of the run executes in C1 tier-3 code; with C1 only (stable) the time is the same 8.1 s, i.e. neither fewer ops nor less allocation shows, because time per op is about 60 ns in real code against 4-15 ns in micro cases (cache misses, megamorphic helpers, call setup); (2) the profile is flat: no single op, helper or native is above about 8% (VM.loop self 34%, Frame.push 8%, frame release+take 8%, getPropIC/icGetHit 4%, layout 5%, compile+parse 6%).
On the device ART the balance differs (allocation, GC and boxing cost more, no HotSpot deopt storm), so the allocation cuts should count for more there; that is unverified.

## Done (in commit order, see git log for numbers)
1. measurement tooling, opcode histogram (OP_PROFILE), notes
2. shared empty args, boxed small ints, pooled frames for native->JS calls
3. node-differential `props.js` (118 cases)
4. no argument array per call
5. shapes (storage only)
6. inline caches, GET_METHOD/GET_LENGTH, delete keeps shapes, fuzzer (`JsFuzzTest`, 1500 programs vs node)
7. NEW with pooled frames and direct arguments, cheaper frame release
8. compiler peephole (DUP/STORE_REG/POP, LOAD_ARG/STORE_REG, LOAD_REG pairs, LOAD_REG+GET_PROP/GET_METHOD, compare+JUMP_FALSE) and helpers moved out of VM.loop
9. integer bit-op results from shared boxes, toInt32 fast path
10. lexer names without a builder, shared scope resolutions
11. `VmMethodSizeTest` guards the 8000-byte limit

## Tried and reverted / rejected
- Operand stack pointer and array in locals inside `loop`: passed all tests but 5-10% slower on HotSpot (method calls, property access, switch) and larger bytecode (an inline push is bigger than a call). Might help ART/C1; unmeasured there. Would free about 1300 bytes of loop size.
- Caching `<style>` rule splits in `SheetObj` (CSS-in-JS calls insertRule hundreds of times; `rules()` re-splits the whole text each time, about 3% of BBC): priming the cache from `write()` is not exact (a written rule may itself hold several top-level rules), so it was dropped. A proper fix keeps the rule list as the source of truth.

## Not done (ideas, with estimates)
- Rope strings (`s += x` is still quadratic: JsBench string building allocates 1 GB for 20 k appends). Needs a flatten point at every `is String` use; not attempted.
- Lazy compilation of function bodies: parse+compile is about 6% of BBC (Parser 1%, Lexer 1%, Analyzer 2%, Compiler 1.5%); lazy compile would save part of the Compiler share only, without a pre-parser.
- Global variable inline cache (`LOAD_GLOBAL` does two hash lookups; 0.5% of BBC ops, but all of the script-level `var` accesses in JsBench "property access").
- Intrinsic calls for `charCodeAt`/`Array.isArray`/`push`/`hasOwnProperty` without an argument array (1.9 M charCodeAt calls on BBC, about 2%).
- Lazy `length`/`name`/`prototype` of closures (about 350 bytes per function closure).
- Scope objects: `scopeFor` copies a template array per PUSH_SCOPE (120 MB on BBC); a Scope with inline slots would halve that.
- A register-based instruction set would cut the 113 M ops by about half; the only change that could still bring a 2x on the interpreter itself.

## Correctness evidence
- `:engine:test`: 411 tests (408 at the start + `props.js` differential vs Node 22, `JsFuzzTest`, `VmMethodSizeTest`), all pass, also with `-Pnoshapes` (every object in dictionary mode, no caches).
- `JsFuzzTest`: random programs (adds, deletes, defineProperty attributes and accessors on objects and prototypes, freeze/seal/preventExtensions, setPrototypeOf, hot sites mutated in later rounds, int/double/string arithmetic) vs Node: 120 programs per run, 1500 with `-Pfuzz=1500 -Pfuzzseed=5000` (passed); an injected bug in the prototype-shape check is caught (400 programs).
- Real pages (replays): DOM serialisation after load is byte-identical between the base engine and this branch for BBC (sha1 999bff28...), Wikipedia and react.dev; Guardian differs only in 60 characters of random page-view ids (two runs of the base engine differ in the same 60); PNG renders are identical for BBC, Wikipedia and react.dev; Guardian's PNG was identical in 3 of 4 runs of the new build and in all runs of the base, one run of the new build lacked the header's "Sign in" link (a late, timing-dependent render; not reproduced, DOM identical).
- Memory: PageReleaseTest and CompiledCodeMemoryTest are in the suite; `MemSoak` multi-site (react.dev, Wikipedia, Guardian, BBC; 32 loads, -Xmx512m, SOAK_DROP=1): heap after GC flat (270 MB after close vs 274 MB for the base engine).
- Interruption and budgets: ScriptInterruptTest and LongTasksTest pass; `tick()` is unchanged on calls and backward jumps.

## Known risks
- `VM.loop` is 7977 bytes, 23 under HotSpot's 8000 limit (VmMethodSizeTest guards it); adding an op means moving another out first.
- Shapes: a new JSObject subclass that overrides `get`/`getOwnProperty`/`set`/`hasProperty` must call `toDict()` in `init` (see the six existing ones), otherwise inline caches bypass its overrides.
- Inline-cache entries are keyed on shapes only; anything that changes an object's own-property set without going through `putProp`/`removeProp`/`toDict` (none today) would break them.
- The peephole in `Compiler.Ctx.fuse` relies on every label being captured through `c.n` or `patch()`; a new place that remembers a code position another way (reading `c.pos`) must go through `c.n`.
- Frame pooling now covers native-to-JS calls (`callFunction`) and `new`; frames of generators, async functions and anything after a throw are never pooled.
