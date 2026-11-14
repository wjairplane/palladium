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

## Done
(nothing yet)

## Next / ideas in order
see commit log.

## Known risks
