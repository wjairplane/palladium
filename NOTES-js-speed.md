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


## reCAPTCHA worker computation (November 2026, branch `recaptcha-speed`)
Why: on https://www.google.com/recaptcha/api2/demo the checkbox tap makes reCAPTCHA's Web Worker run about 100 M interpreter ops (an obfuscated VM written in JS: every function takes ~30 parameters, makes constant tables like `[23,"W","push"]` on each call, tests a selector with `(p>>1&7)==2&&...`, decodes strings with `charCodeAt`/`^`/`fromCharCode`). On this container (HotSpot 21) that is 2.3-2.9 s per task (script task 0.4-0.9 s extra), more than the old worker budget (2.5 s), and Chromium needs well under a second.

Tools added (all off by default): `-Dpalladium.jssample=<ms>` (JS-level sampling profiler, `JsSampler.kt`: self time per JS function and chains, split into worker (W) and page (P) samples, 0.5 s timeline); `JsBench --file x.js [runs]` (one script, best of N); `desktop/bench/recaptcha-like.js` and `micro-ops.js` (ns per iteration of small constructs); `SNAP_STRIP=cb` (query parameters left out of the snapshot key: reCAPTCHA's anchor URL has a per-load `cb=`); `OP_PROFILE` now also counts the ops run by worker tasks (`worker tasks: N ops`); `-Dpalladium.msg.trace` (every window.postMessage, frame opens, timers of 2 s or more), `-Dpalladium.workers.trace` (task times, worker timers), `-Dpalladium.js.trace.errors` (every Error made, with its stack top). Recipe: `SNAP=/tmp/claude-0/rcsnap SNAP_STRIP=cb PROFILE_TAPS='css=iframe[title*=reCAPTCHA] >>> css=#recaptcha-anchor@6000' java -Dpalladium.workers.trace=1 ... LoadProfile https://www.google.com/recaptcha/api2/demo 1385 20` (record once with the same env and a live network; the challenge's own requests need the network, so judge the challenge live).

What the profile says: flat. Worker task = 123 M ops (BBC page load: 113-158 M for scale); LOAD_REG 12%, PUSH_INT 13.5%, ARG_REG 8.2%, GET_ELEM 6.2%, POP 5%, LOAD_SCOPE 4%, ARRAY_PUSH 2.7%; 3.4 M of the ops were bit operators dispatched through `coldOp` (two switches); frames of functions with 24 or more registers (all of reCAPTCHA's) were never pooled (a Frame, a register array and an operand stack per call; the operand stack of a deep expression also regrew on every call: `Frame.push` grew to 5-10% of the samples). Per op that is 20-25 ns in this workload against 5-10 ns in tight micro loops (JIT: `VM.loop` is C2-compiled and deoptimised about six times in a load, each recompile of the 7.4 KB method takes 0.3-1 s; with `-XX:TieredStopAtLevel=1`, a stand-in for a weaker compiler such as ART's, the same task takes 3.7-4.2 s against 4.3-4.4 s before).

Changes (VM): `ARG_RUN first-arg first-reg count` replaces runs of `ARG_REG` (30 parameters: one op, copies only the arguments passed; the rest stay undefined as the frame starts); `BAND_I/BOR_I/BXOR_I/SHL_I/SHR_I/USHR_I/ADD_I/SUB_I/MOD_I` (PUSH_INT + operator, one shared loop case and one helper `binI`), `GET_ELEM_I` (`C[0]`), `ARRAY_CONST` (an array literal of numbers, strings, null and booleans is one op copying a template; `ARRAY n` now sizes the list), the bit operators moved from `coldOp` into the loop (`bitop` helper), the comparison ops and `RETURN_VIA_FINALLY`/`END_FINALLY` moved to helpers (that freed 780 bytes: `VM.loop` is 7398 bytes now, was 7950, limit 8000), `POOL_REGS` 24 -> 72 (frames of big functions are pooled), the operand stack size a code needed is remembered (`FunctionCode.stackHint`) and new frames start with it (pooled frames with stacks up to 256 are kept). Differential test `fusion.js` (4496 lines against Node 22) covers the new ops.

Measurements (desktop, HotSpot 21, this container; noise +-25% on the cold replay): worker computation ops 123.4 M -> 98.6 M (-20%); worker busy time of the reCAPTCHA replay (script task + computation, long budget) base 3.2 / 3.2 / 3.9 / 3.4 s, now 3.2 / 3.7 / 3.0 / 3.0 s (about -6%, inside the noise); with C1 only 4.3-4.4 -> 3.7-4.2 s (about -12%); warm second load of the page in the same JVM: the computation still takes 2.5-2.7 s, so it is not JIT warm-up: it is the number of ops times a high cost per op. **The aim of the task (computation under 1 s) was not reached; the factor is about 1.1-1.2x.** JsBench, three interleaved rounds each, geometric mean of new/base: 1.016, 1.041, 1.052 over the 17 older cases (calls 0.97, method calls 1.02, array loops 1.05, closures 1.10 and a re-measure with five interleaved pairs per case gave parity: method calls 168/170 ms, closures 155/157, array loops 181/186, calls 30/28), compile bundle 0.80; the two new cases `obfuscated decode` and `obfuscated dispatch` track this workload (103 ms and 57 ms after, 56 MB and 30 MB). BBC replay scripts ms (three interleaved runs): base 10.8 / 9.6 / 10.6 s, now 10.2 / 10.2 / 9.2 s; NYT replay: both reach the 16 s deadline, allocation 3688 / 3725 MB -> 3560 / 3665 MB.

What would still give a lot (not done): a register-based instruction set (the profile is LOAD_REG/POP/STORE_REG/PUSH traffic: about half the ops would go), superinstructions for `LOAD_REG + GET_ELEM_I` (2.6% of pairs), `JUMP_FALSE_KEEP + POP` from `cond && expr;` statements (2.7%), compiling `a && b;` as `if (a) b;`; calls: `release` clears 40 registers and the argument buffer for each 30-parameter call and `call` copies the arguments twice (operand stack -> argBuf -> registers): reading the arguments straight from the caller's stack would cut about a third of the call cost (calls are about 30% of the samples).


## Recursion depth (November 2026)
Why: NYT's ad script `warp.media.net/js/tags/clientag.js` logged two unhandled `RangeError: Maximum call stack size exceeded`. Measured against Node 22 (plain `function f(n){return f(n+1)}`):

| shape | Node 22 | before | after |
|---|---|---|---|
| plain recursion | 10460 | 5996 | 14396 |
| 6 locals | 6969 | 5996 | 14396 |
| getter / toString / valueOf / Proxy get / call / apply / Reflect.apply | 3138 / 2919 / 4184 / 3586 / 8966 / 8364 / 7842 | 3999 | 3999 |
| forEach / map | 2789 / 2510 | 2998 | 3999 |
| `for in` walker | 5457 | 5996 | 14396 |
| `new F` recursion | 4482 | 5996 | 14396 |

Cause: not the thread (`palladium-js` and the workers on it already have 64 MB; a nested native re-entry costs 3-4 KB of Java stack, 4000 of them 15 MB). Two counters: `inlineDepth < 2000` (script-to-script calls with heap frames, shared by every nested `run`) and `MAX_RUN_DEPTH = 4000` (nested `run`s). After 2000 open frames every further call went through `run`, so a plain function overflowed at 2000 + 4000. Now `MAX_INLINE = 10400` (heap frames, no Java stack) and the run limit stays 4000. `StackOverflowError` is still turned into the same RangeError by `run` (a thread with 1 MB gets it earlier; `RecursionDepthTest` covers both).
`RecursionDepthTest`: depth per shape, overflow caught and the engine working afterwards (also `finally` blocks and promise jobs), infinite recursion through getters, setters, toString, valueOf, toJSON, Proxy traps and JSON replacers on 64 MB and 1 MB.

clientag.js itself: its Promise polyfill resolves synchronously; `i(t)` (`n.promise.then(() => i(t))`) recurses without end when the IntersectionObserver callback resolves `n` while another element's waiter is still pending (`n = v6()` runs after `n.resolve()` returns, so the waiter sees the already-resolved `n`). The same code overflows in V8 (reproduced in Node 22), so that error is likely also thrown in Chrome; the depth raise cannot remove it.
