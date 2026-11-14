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

JsBench baseline: see `bench-base` table in the report section below.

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

## Done (in commit order, see git log for numbers)
1. measurement tooling, opcode histogram (OP_PROFILE), notes
2. shared empty args, boxed small ints, pooled frames for native->JS calls
3. node-differential `props.js` (118 cases)
4. no argument array per call
5. shapes (storage only)
6. inline caches, GET_METHOD/GET_LENGTH, delete keeps shapes, fuzzer (`JsFuzzTest`, 1500 programs vs node)

## Next / ideas in order
see commit log.

## Known risks
