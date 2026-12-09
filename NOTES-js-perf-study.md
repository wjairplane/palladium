# JS speed study: can the engine pass Cloudflare's Turnstile challenge? (2026-12-09)

Branch `claude/vibrant-pascal-rjo805`. Measurement study: no engine change is committed. Everything marked **measured** was run in this
container (4 vCPU, HotSpot JDK 21.0.12, G1 default, Node 22.23, Playwright Chromium 1243 = Chrome 140); everything marked **estimate** was not.
No number here comes from a phone. Third-party code (the captured challenge) is not in the repo; the harness is described in the appendix.

## Verdict

* The cost is **not** a missing feature or a hot spot: the widget frame runs about **2.8 billion** of our bytecode ops (obfuscated VM inside our VM), over 95 % in `VM.loop`
  and its helpers, at about 16 ns/op. It takes **44 s** here from the frame's first `fo` POST to its last `fo` POST; Chromium does the same bytes in **2.6 s** (17x), a
  JIT-less V8 (`--jitless`, Ignition) in **12.2 s** (we are **3.6x slower than a good interpreter**).
* **Interpreter work alone cannot get to ~15 s on a phone.** Measured/estimated interpreter gains stack to about **2x (realistic) to 3x (optimistic)**; the ceiling, an
  interpreter as good as V8's Ignition, is 3.6x. A phone needs roughly **4x (if it were as fast as this container) to 11x (3x slower than this container)** over today.
* **A JIT is needed**, and a baseline one is probably enough only if combined with the interpreter fixes: V8's own tier ladder on this exact workload says a baseline
  compiler (Sparkplug) is 2.2x over Ignition and a feedback-specialising mid tier (Maglev) is 6x; TurboFan adds nothing here. For us that translates (estimate) to
  **5-10x over today's interpreter for a baseline JVM/dex-bytecode JIT**, 10-20x with int32/double specialisation. That is 4-8 weeks of agent work for a baseline JIT
  plus 2-4 for hardening/specialisation, with real Android-specific risk (generated dex under ART, warm-up in ART's interpreter). Even then it is a bet, not a guarantee.
* **Threading (cross-origin frame on its own thread) does not make the compute faster** (the frame is one JS thread); it only stops the parent page being starved. Cheap
  (1-2 weeks), worth doing later, not a speed fix.
* Caveat on "pass": speed is *necessary*, not shown *sufficient*. With a 150 s cap the frame finishes and posts its result, yet w3.org answers 403 with a new challenge
  (NOTES-cloudflare.md); headless Chromium from this datacenter address stops at the interactive checkbox too. Nobody has seen a pass from this container.

## Workload used (measured, reproducible offline)

w3.org served the real managed challenge to this container today (`GET /` 403, orchestrate script 637 KB, `api.js` 87 KB, widget frame HTML 661 KB with a 626 KB inline
script, two `fo` POST responses of 2.1 MB and 277 KB). I recorded it with `SNAP=` (three independent recordings, different rays, frame timelines within about +-10 %) and
built a replay: the recorded responses are served by URL; two things the existing `Snapshot` could not do were added (see appendix): POSTs keyed by URL + sequence number
(the page and frame POST the same `fo` URL several times with different answers) and the Turnstile widget id (`/rch/<id>/`, random per load in `api.js` and repeated inside the
recorded frame HTML) rewritten to this load's id. Replay then reproduces the live behaviour: frame ready at ~5 s, then the compute phases below.

Replay timeline of our engine (time since process start, `SNAP_TIME_LOG` lines): page POST 3.0 s; frame HTML 4.5 s; **frame `fo` POST (2.1 MB answer, compute starts) 6.0 s**;
`ci` 16.9 s; `pat`/`i` 26.1 s; two `eb` POSTs 40.7 s; `data:,` 45.4 s; **last frame `fo` POST 50.7 s**; the page's own result POST 56.2 s. Compute = 44.0-44.7 s (two runs: 43.7 and 44.3 s).
Parse/compile is negligible (Lexer/Parser < 0.3 % of samples). The frame's Web Worker does no work (0 ms busy). 16 forced layouts, no canvas.

What the code is (read from the captured frame script): Cloudflare's generated JS VM. Names change per request; every constant is an opaque expression: `893194723 ^ _0x0368de`
where `var _0x0368de = (a=>a).length + 893194719` (one `var`, assigned once, read 6,278 times), literal trees like `56267^(455017^1727)^28358`, `case` labels made of such trees,
dispatchers `A=function(ME,MB,Mi,Me){var MJ;switch(MJ=[MB,Me],3278^ME){case 158203:return(0,MJ[0])(Mi,MJ[1]); ...}}` (an array literal per call, then a call through an array element),
lazily decoded string constants `a3||(a3=a0("base64"))`, `switch(kmb[lmb++])` over decoded strings, big `switch(x^_0x0368de)` bodies with `for(;;)` loops over arrays and bit-twiddling.

## Reference engines on the same bytes (measured)

Chromium replays the same snapshot through `page.route` (`chromium-replay.js`). Metric: first frame `fo` POST to last frame `fo` POST (the compute), seconds. Ours: 44.3.

| engine / V8 tier set (`--js-flags`) | seconds | ours / it |
|---|---|---|
| Chromium default (Ignition, Sparkplug, Maglev, TurboFan) | 2.6 (0.68 -> 3.25) | 17x |
| `--no-turbofan` (Ignition + Sparkplug + Maglev) | 2.0 (0.56 -> 2.61) | 22x |
| `--no-turbofan --no-maglev` (Ignition + Sparkplug) | 5.4 (0.65 -> 6.08) | 8.2x |
| `--no-turbofan --no-maglev --no-sparkplug` (Ignition only) | 12.0 (0.89 -> 12.86) | 3.7x |
| `--jitless` | 12.2 (0.93 -> 13.08) | 3.6x |
| **Palladium, today** | **44.3** | 1x |

Micro-benchmark proxy (`cf-like.js`, 8 cases modelled on the patterns above: opaque constants, dispatcher switch, base64/xor string decoding, a tiny bytecode VM, string-switch with
lazy labels, many-argument calls, exceptions, closures; best of 3, ms, total of cases):

| engine | total ms | per case: opaque / dispatch / decode / bytecodeVM / strswitch / manyargs / exceptions / closures |
|---|---|---|
| node (V8 JIT) | 400 | 3 / 6 / 124 / 31 / 36 / 1 / 194 / 5 |
| node `--jitless` | 2191 | 86 / 170 / 834 / 562 / 217 / 141 / 123 / 58 |
| QuickJS-ng 0.18 (pip wheel; plain QuickJS from source was not built) | 3717 | 161 / 295 / 1676 / 633 / 373 / 195 / 82 / 302 |
| Palladium (JsBench --file, best of 3) | 11,400 | 1080 / 1266 / 3200 / 2780 / 1215 / 565 / 90 / 440 |

Palladium is 5.2x jitless V8, 3.1x QuickJS-ng, 28x V8 JIT on this proxy (the real workload: 3.6x and 17-22x). So the proxy is about 1.4x harsher than the real thing against an
interpreter and a fair stand-in for relative questions; its absolute numbers are not the workload's. The only case where we beat everyone is exceptions (no stack-capture cost).

## Where our time goes (measured)

Ops (`OP_PROFILE` build, whole replay up to and past the last POST, 170 s): 3.10 G ops in total; the compute alone is about 2.8 G (estimate: 139 s of it at ~20 M ops/s; the OP_PROFILE build runs about 3x slower, so
the counts come from complete runs, not 54 s cut-offs, which are not comparable between builds). Mix of the hot phase: PUSH_INT 11.9 %, LOAD_REG 11.8 %, LOAD_SCOPE 9.7 %, BXOR 9.0 %, GET_ELEM 5.4 %, STORE_REG 5.1 %, BXOR_I 4.4 %, LOAD_REG2 4.0 %,
POP 3.4 %, PUSH_UNDEF 2.5 %, SEQ 2.5 %, JUMP_TRUE 2.3 %, CALL 2.3 %, ARRAY_PUSH 2.0 %, GET_ELEM_I 1.9 %. Top triples: `PUSH_INT LOAD_SCOPE BXOR` 5.2 % (that is `literal ^ _0x0368de`),
`LOAD_REG PUSH_INT LOAD_SCOPE` 2.4 %, `LOAD_SCOPE BXOR GET_ELEM` 2.4 %. Calls: 30 M JS->JS `CALL`s, 8.3 M native calls (charCodeAt 2.1 M, fromCharCode 2.0 M, isNaN 2.0 M, `call` 1.8 M),
named property gets only 157 K IC hits: **inline caches and shapes are irrelevant here**, the work is array element access, int32 arithmetic and calls.

JFR (`settings=profile`, 4,080 samples on `palladium-js`, same replay): `VM.loop` 39.3 %, `Frame.push` 17.3 %, `VM.getElemI` 7.8 %, `VM.bitop` 7.1 %, `VM.release` (frame recycling) 6.5 %,
`Frame.<init>` 2.2 %, `binI` 1.8 %, `Double.valueOf` 1.8 %, `VM.call` 1.7 %, `toInt32` 1.5 %. Calls (release + init + call + takeFrame + fills) are about 12 %. Natives, DOM, layout, strings: < 3 % together.
JS-level sampler (`-Dpalladium.jssample`): flat; the largest self time of any JS function is 3 %.

Allocation: JFR allocation samples estimate **16.7 GB of `java.lang.Double` in the 58 s run (78 % of all allocation; about 1 G boxes)**, then `Object[]` 1.7 GB, `JSArray` 1.0 GB, `ArrayList` 0.45 GB,
closures 0.25 GB. Results of bit operations are 32-bit values outside `Dbl`'s small-int cache (-128..1023), so almost every BXOR allocates. GC pauses are only 0.85 s of 58 s, but the cost is in the
allocation and G1's write barrier on every reference store into the operand stack (`Frame.push` 17 %):

| JVM variant (same replay, compute seconds) | s | vs base |
|---|---|---|
| default (G1, tiered C1+C2) | 43.7 / 44.3 | 1.00 |
| C2 only (`-XX:-TieredCompilation`) | 42.3 | 0.96 |
| **C1 only** (`-XX:TieredStopAtLevel=1`, a stand-in for a weaker JIT such as ART's) | **66.4** | **1.50** |
| ParallelGC default young gen | 37.5 | 0.85 |
| SerialGC | 36.5 | 0.83 |
| ParallelGC, `-Xmn1200m -Xmx3g` | 33.7 | 0.76 |

So 17-24 % of our time is allocation + GC barriers of boxed values, and a compiler weaker than C2 costs 1.5x. (ART is not HotSpot: its collector and allocator have their own costs, unknown here.)

## Options, with expected payoff

Speed-ups are against today's 44 s compute and are not additive; "est." = not measured.

| option | payoff | how obtained | effort (agent work) | risk |
|---|---|---|---|---|
| (a) Unboxed numbers: parallel `DoubleArray`/`LongArray` beside the `Object[]` stack and registers, box only when a value escapes to an object/array/native | 1.2-1.3x on HotSpot (the Serial/Parallel GC runs above bound it: 0.76-0.85); more on ART, where allocation and the write barrier cost more (est.) | proxy measurement + reasoning | 2-4 weeks (VM stack, regs, args, calls, generators, every op) | medium: touches every op; the 8000-byte `VM.loop` limit (HotSpot) already binds |
| (b) Inline caches / shapes | ~0-3 % on this workload (157 K named gets in 3 G ops); already built | measured op counts | 0 | none |
| (c1) **Constant folding** of literal integer trees (`foldNum` in `Compiler`: `+ - * & \| ^ << >> >>> ~` and unary minus on literals) | **1.09x** alone (44.3 -> 40.7 s) | **prototyped and measured** | 1-2 days incl. tests | low |
| (c2) c1 plus treating an effectively-constant `var` as its value (`_0x0368de`: one declaration at the top of the IIFE, never assigned, initialiser `(arrow).length + literal`) | **1.32x** (44.3 -> 33.5 s); ops 3.10 G -> 2.45 G (-21 %) | prototyped by patching the frame HTML (`_0x0368de` -> `893194720`) plus c1; the analysis itself was not written | 3-5 days for a conservative analysis (single declaration, no assignment/`eval`/`with`, reads textually after it) and a differential test; a guarded speculation (check at the declaration, specialise) is safer | medium: it is tuned to this obfuscator (Cloudflare can change `_0x0368de`'s shape); the generic form is a JIT's job |
| (c3) Register-based bytecode or more superinstructions (`LOAD_REG2`, `PUSH_INT`+op, compare+branch exist; `LOAD_SCOPE`+`BXOR`, `LOAD_REG`+`GET_ELEM_I`, array-literal + call packs) | ~1.2-1.3x (est., the textbook gain of a register VM over a stack VM and the 40-50 % of ops that are PUSH/LOAD/STORE/POP traffic here) | not prototyped | 3-4 weeks for a new instruction set; 1 week for a handful of superinstructions (~1.05-1.1x) | medium-high for the rewrite |
| (d) Cheaper call frames (read arguments from the caller's stack, no `argBuf` copy, no 40-register clear per call, lazy frame fields) | 1.05-1.10x (est.; calls are about 12 % of samples) | profile | 1 week | low |
| (e) String ropes/builders | ~0 here (`StrAcc` exists; strings are < 1 % of samples); matters for other pages | profile | n/a | n/a |
| (f) Cross-origin frame on its own thread (`ScriptRunner(this, null)` instead of the parent's executor for a different-origin frame; messages already async) | **0x on the compute** (one JS thread); the parent's `meow` heartbeats (13 in the first 16 s of the replay) and `food` acks stop stalling, and the page keeps rendering; frees a core on a phone | design reading (`ScriptRunner.executor`), not prototyped | 1-2 weeks incl. thread-safety of shared state | medium: any cross-realm call that today relies on the shared thread |
| (g) Baseline JIT: translate our stack bytecode per hot function to JVM bytecode (desktop) / dex (Android via `InMemoryDexClassLoader`, API 26 = our minSdk), generic helpers with `instanceof Double` fast paths, interpreter fallback for generators/async/`with`/`eval` | **5-10x** (est.) with boxed values; **10-20x** with int32/double specialisation and guards (est.) | see "JIT evidence" below | baseline 4-6 weeks; hardening (budget ticks on back-edges, stack traces, exceptions, test262 and the node differential fuzzer) 2-3 weeks; specialisation 2-4 weeks | high: dex emission (dexmaker or an own minimal writer, no D8 at runtime), ART verification/hotness thresholds and warm-up in ART's interpreter, code-cache and memory, none checked on a device |
| (h) Closure-threaded code (AST or bytecode to Kotlin lambdas) | 1.5-2.5x (est., typical for closure compilation over a bytecode switch; not measured here) | none | 3-4 weeks | medium; no dex needed |

### JIT evidence (what is measured and what is not)

* **V8 tier ladder, measured** (table above): Ignition 12.0 s -> +Sparkplug (baseline, no feedback specialisation, just removes dispatch) 5.4 s (2.2x) -> +Maglev (SSA, feedback, int32 unboxing) 2.0 s (6x).
  TurboFan on top gives nothing for this code (2.6 s). Relative to our 44 s: Ignition is 3.7x faster, Sparkplug 8.2x, Maglev 22x. A baseline JIT of ours should be near Sparkplug *relative to a good interpreter*,
  but starts from an interpreter that is 3.7x behind Ignition, so the 8x row is the realistic baseline ceiling and 22x the specialising ceiling, before our boxing and call overheads and ART's weaker compiler.
* **Hand-written JVM code as a JIT would emit it** (`JitCeiling.java`, HotSpot C2, best of 12, ms; our interpreter on the same two cases from `cf-like.js` in brackets):
  opaque constants 3M iterations: generic boxed helpers 50 ms, int-specialised 3.9 ms (ours 1080); tiny bytecode VM 6M steps: generic 82 ms, int-specialised 10 ms (ours 2780).
  That is 21-35x (generic) and 275-285x (int) on loops that fit in one method with perfect inlining, so a ceiling only. The real code is call-dominated (array-element calls through dispatchers); the 5-10x estimate
  discounts for that, for megamorphic call sites and for ART. **On ART it is unmeasured**; C1 only costs 1.5x on our own interpreter (above), and ART runs freshly loaded dex in its interpreter until its JIT compiles the method.

## The phone factor (estimate)

No phone number exists for this workload. What is known: the tablet's earlier Wikipedia Cat load (`scripts 4428 ms`, NOTES-memory.md, good build) against 3.9-5.5 s of scripts for the same page replayed in this container today
(measured, cold, 1385 px) says a recent tablet is about **1.0-1.2x** this container on DOM-heavy script work, with 3x slow episodes under power/thermal pressure (the same note). On VM-op-heavy code the engine on ART additionally loses
the C2 compiler: our interpreter is 1.5x slower under C1 only (measured). So a **phone factor P of about 1.5x (flagship, warm) to 3x (mid-range or throttled)** against this container is a fair planning range, 2-2.5x central. The report that the
widget was still "Verifying..." at 20 s is consistent with any P (the container is at the 16.9 s `ci` step at that time). Re-measuring on the device is a one-day task with this replay (see Plan).

## How fast must we get (arithmetic, estimate)

Today: whole challenge = 56 s here (page result POST at 56.2 s; 5-6 s of that is the page and frame start-up, which also gets faster with the engine). Target 15 s on the phone:
required speed-up S = 56 * P / 15 = 3.7 * P.

| phone factor P | required S | interpreter only (2x realistic, 3.6x ceiling) | baseline JIT + interpreter fixes (5-10x) | specialising JIT (10-20x) |
|---|---|---|---|---|
| 1.0 (as fast as this container) | 3.7x | only at the ceiling | yes | yes |
| 1.5 | 5.6x | no | yes if >= 6x | yes |
| 2.5 (central) | 9.3x | no (about 70 s; 39 s at the ceiling) | borderline | yes |
| 3.0 | 11x | no | no | borderline |

The interpreter-only column read in time: at P = 2.5, today's ~140 s becomes about 70 s with a realistic 2x, about 40 s at the 3.6x ceiling: nowhere near 15 s.

## Recommended plan

1. **Measure the phone first (1 day).** Ship the replay as a self-test (snapshot in app storage, record the time between the frame's first and last `fo` POST) and get P for one or two real devices. Everything below depends on P. If P <= 1.2 the cheap steps may nearly be enough.
2. **Cheap interpreter steps (1-2 weeks, expected 1.4-1.6x together): c1+c2 (constant folding with a conservative constant-`var` analysis), a few superinstructions (c3, small), cheaper calls (d).** Measured part: 1.32x. These also help every other page and give the JIT a simpler input.
3. **Decide on the JIT after step 1** (g). Do not start it on the hope that the interpreter reaches 15 s: it cannot. Prototype order: (i) JVM-only baseline JIT for hot functions of the existing stack bytecode, validated on this replay (expect 5-8x here), (ii) a dex back end and a one-day ART feasibility test (generate a tiny class, load via `InMemoryDexClassLoader`, time a loop and see when ART's JIT picks it up) *before* committing the weeks, (iii) int32 specialisation.
4. Unboxed stack/registers (a) belongs inside the JIT design (typed locals), not as a separate interpreter rewrite.
5. Threading (f) after speed, to stop the parent's watchdog and heartbeat starvation; it does not shorten the compute. (If the watchdog, not the time, is the failure, this is the one thing that could change the outcome without speed; not tested.)
6. Do not expect this alone to pass: also needs the fingerprint/IP outcome (interactive checkbox from datacenter addresses; unknown from a residential phone). Success criterion for the engineering: the replay's compute at <= 10 s on the phone, i.e. <= 4 s here at P = 2.5.

## Appendix: harness and prototype code (all throwaway, reverted; files live in the session scratchpad, which may be cleared)

Scratchpad `.../scratchpad/cfperf/`: `snap/` (recorded challenge, keyed by SHA-1), `captured/` (readable copy of the bodies), `frame-inline.js` (the 626 KB inline script), `run.sh` (replay: `LIB=<lib dir> ./run.sh <name> <seconds> [jvm args]`),
`T.sh` (compute time from `SNAP_TIME_LOG` output), `chromium-replay.js` (`JSFLAGS="--jitless" node chromium-replay.js 40`), `cf-like.js`, `JitCeiling.java`, `patch-k.py`, `study.patch` (everything below).
Record: `SNAP=<dir> PROFILE_TP_CAP_MS=150000 java -cp "desktop/build/install/desktop/lib/*" app.palladium.desktop.LoadProfile https://www.w3.org/ 412 50` (the challenge is served to this container, not guaranteed elsewhere).
Replay: the same command after the run created `<dir>/COMPLETE` (it does so at load end), with `SNAP_TIME_LOG=1 SNAP_MISS_LOG=1`. Misses at the end are the page's result POSTs, expected.

`Snapshot.kt` changes used (about 14 lines): key normalisation, POST sequence keys, widget-id rewrite, timing log.

```kotlin
// in key(): after the SNAP_STRIP loop
u = u.replace(Regex("/rch/[^/]+/"), "/rch/_/").replace(Regex("/(ci|pat)/([^/]+)/\\d+/[^?#]*"), "/$1/$2/_")
// new members
private val postSeq = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
private fun postKey(req: Request): String = if (req.method == "POST") req.url + "#post" + postSeq.computeIfAbsent(req.url) { java.util.concurrent.atomic.AtomicInteger() }.getAndIncrement() else req.url
private val t0 = System.currentTimeMillis()
// replay: var k = key(postKey(req)) ; record: asked.set(postKey(req)) ; and when SNAP_TIME_LOG=1 print "snaptime <ms> <method> <url>"
// replay body: if the request URL has /rch/<nid>/ and the recorded URL has /rch/<oid>/, replace oid by nid in the body (ISO_8859_1 round trip)
```

Compiler constant folding (c1), `Compiler.kt`, about 20 lines, not validated by the test suite (only by the replay completing with the same request sequence):

```kotlin
private fun numConst(v: Double) { if (v == Math.floor(v) && v >= -1e9 && v <= 1e9 && !(v == 0.0 && 1 / v < 0)) c.emit(Op.PUSH_INT, v.toInt()) else c.emit(Op.PUSH_CONST, c.const(v)) }
private fun foldNum(e: Node): Double? = when (e) {
    is NumLit -> e.value
    is Unary -> { val v = foldNum(e.arg); if (v == null) null else when (e.op) { "-" -> -v; "+" -> v; "~" -> JS.toInt32(v).inv().toDouble(); else -> null } }
    is Binary -> { val a = foldNum(e.left); val b = if (a != null) foldNum(e.right) else null
        if (a == null || b == null) null else when (e.op) {
            "+" -> a + b; "-" -> a - b; "*" -> a * b
            "&" -> (JS.toInt32(a) and JS.toInt32(b)).toDouble(); "|" -> (JS.toInt32(a) or JS.toInt32(b)).toDouble(); "^" -> (JS.toInt32(a) xor JS.toInt32(b)).toDouble()
            "<<" -> (JS.toInt32(a) shl (JS.toInt32(b) and 31)).toDouble(); ">>" -> (JS.toInt32(a) shr (JS.toInt32(b) and 31)).toDouble()
            ">>>" -> ((JS.toInt32(a).toLong() and 0xFFFFFFFFL) ushr (JS.toInt32(b) and 31)).toDouble()
            else -> null } }
    else -> null
}
// expr(): `is NumLit -> numConst(e.value)`; in `is Binary` first `val folded = foldNum(e); if (folded != null) { numConst(folded); return }`;
// in `is Unary` the same for ~ - +
```

c2 experiment: `PROFILE_PATCH_CMD="python3 -I patch-k.py" PROFILE_PATCH_URL=turnstile/f/av0` where `patch-k.py` keeps `var _0x0368de=893194720;` and replaces every other `_0x0368de` by `893194720`.

## Honest limits

One challenge instance (managed Turnstile on w3.org, today, one datacenter address); the ratios were stable across three recordings but the VM Cloudflare serves can change. Timings have about +-3 % run-to-run noise (two base runs
43.7/44.3 s), the micro-benchmarks +-15 %. The ops-per-second of the `OP_PROFILE` build is not comparable to the normal build. The GC-variant table is a proxy for allocation cost, not an ART measurement. All JIT and ART statements, all
effort figures and the phone factor are estimates. The fold prototype was not run through `:engine:test`. QuickJS-ng, not Bellard's QuickJS, was the interpreter reference (the pip wheel was the quick route; building the upstream tarball was not done).

## Results of the cheap interpreter fixes (2026-12-10)

Base 5a22988, final 3509480. Each step is its own commit.

Cloudflare replay, compute seconds (first to last frame `fo` POST; noise about +-4 %):

| Build | Compute s |
|---|---|
| Baseline | 44.8 (43.2 / 45.4 / 45.9) |
| Fold literal expressions, big integers from the constant table | 35.3 |
| + effectively constant variables | 33.3 |
| + switch table | 30.2 to 34.1 |
| + comma/array/propkey/frame pool/superinstructions | 29.3 to 31.1 |
| Final (HEAD) | 30.4 (28.6 / 31.4 / 31.3) |

About 1.47x. Ops executed fell from 3.10G to 2.21G. The biggest single win was moving large integers out of PUSH_INT (they allocated a Double on every run): the fold step alone gave about 1.28x. Seq/ARRAY_N, the frame pool (256 per register count) and the three superinstructions (r[imm], === + jump if true, store then load) are each inside the noise on time; their op counts are deterministic (about 190M fewer ops from the superinstructions).

Constant-variable rules (Analyzer, `markConstVars`): only declarations in a scope's prologue (function declarations, directives, declarations whose initialiser is a constant, function literal or absent); the initialiser must fold from already-known constants; exactly one write, no Annex B extra write; kind var/let/const; scope not dynamic (eval/with) and not an eval scope; in the global scope only `const` (top-level `var` is a property of the global object and is never folded). The declaration and its store stay; only reads in the same program are replaced.

JsBench (generic page-shaped cases): geometric mean 1.06 over three interleaved rounds, noise dominated (rounds 1.065 / 1.056 / 1.31); a second five-build comparison gave 0.93 to 1.04. No regression and no real gain on generic micro-cases.

Page loads, 'scripts ms' replaying recorded snapshots (3 rounds, base then new): BBC 9733 -> 8044 (8595/10151/10454 vs 9403/7620/7110), Wikipedia Cat 4261 -> 4060, NYT capped at the 16 s limit in both (no signal), React page 3572 -> 4035 (slower, within the spread of live content but not a gain). Live runs through the proxy showed no difference (Wikipedia 4721 vs 4641, BBC 9991 vs 10368, Google 1109 vs 1544 with different content). Zero js errors in every run. Ordinary page scripts are not constant-heavy; the gain is for obfuscated VMs such as Cloudflare's.

Dropped: a bigger boxed-integer cache (160M hits, only 1.7M below 4096, 60M above 2^20: no gain); unboxed number representation (bitop results are 65 % cache hits, the rest is inherent without a redesign); Parallel GC (no gain). Nothing was measured on ART, where allocation costs more, so the reduced Double allocation may matter more on the phone than here.

Tests: `:engine:test` green (TapTest flaky, passes alone), `:desktop:test` green, test262 40723 pass with 0 regressions, VM.loop 7717 bytes.
