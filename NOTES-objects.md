# JS object representation: values in slots, attributes in the shape

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, kept current at every commit. Read `NOTES-js-speed.md` (shapes, inline caches, the
`VM.loop` size limit) and `NOTES-memory.md` first.

## Why
On the phone (512 MB heap) a hydrated nytimes.com reaches 428-455 MB and the guard drops caches three times in two minutes; the page needs
820-900 MB on the desktop JVM. The biggest item is the object model: every data property of every script object was a `Prop` (24 B) in a slot.

## Measurements before any change (step 1)
Method: `MemSoak` replay of the recorded NYT snapshot (`/tmp/claude-0/snap3/nyt`; the live site answers 403 from this container, so a live
run is not possible here) with a 3 GB heap, 90 s open, class histogram by `jcmd GC.class_histogram`
(`/tmp/claude-0/obj/nyt-replay.sh <lib> <out> 3g 90 30`). The replay keeps hydrating without end (lazy chunks missing, see NOTES-memory
finding A), so compare at equal times, not "plateaus". Baseline = commit 5ed6934.

NYT replay, after the load and 90 s open (live set after GC 838 MB):

| class | instances | MB |
|---|---|---|
| `Prop` | 10,260,383 | 246.2 |
| `byte[]` (strings, CSS/JS text, buffers) | 750,517 | 137.5 |
| `Prop[]` (slot arrays) | 2,007,517 | 96.2 |
| `JSObject` | 1,603,239 | 64.1 |
| `Object[]` (dense array storage, scopes, ...) | 961,367 | 40.8 |
| `int[]` (bytecode) | 219,292 | 40.7 |
| `JSArray` | 523,174 | 29.3 |
| `Double` | 979,383 | 23.5 |
| `Closure` | 332,413 | 21.3 |
| `String` | 849,351 | 20.4 |
| `ArrayList` (JSArray.dense wrappers etc.) | 819,857 | 19.7 |
| `LinkedHashMap$Entry` (dictionary-mode objects) | 353,900 | 14.2 |
| `HashMap$Node` | 358,712 | 11.5 |
| `VarInfo`, `FunctionCode`, `PropIC`, `Scope`, `Declaration`, `Element`, `NodeObj` | | 5-10 each |

(dwell timeline of the same run: 283 MB at 3 s, 481 MB at 30 s, 649 MB at 61 s, 815 MB at 90 s; `Prop` count 4.4 M, 7.2 M, 10.0 M.)

So `Prop` objects alone are 29% of the heap; with the slot arrays holding them 41%. Per script object: `JSObject` 40 B + slot array
(16 + 4n, n = 4, 8, 16 by doubling) + 24 B per property. Dense arrays: `JSArray` 56 B + `ArrayList` 24 B + `Object[]` (10 elements on the
first add: 56 B) + a boxed `Double` (24 B) per number. A closure of a plain `function` costs `Closure` 64 B + slots + 3 `Prop` + the
`prototype` object (40 B + slots + 2 `Prop`): about 264 B.

BBC replay (167 MB after GC): `Prop` 441 K = 10.6 MB (6%), `Prop[]` 4.2 MB; the rest is mostly `int[]` (85 MB, bitmaps) and `byte[]`.
Wikipedia desktop (84 MB): `Prop` 42 K = 1 MB (1%): JS objects hardly matter there, DOM/layout/text do.

## Design (as built)
- **Slots hold values.** `JSObject.slots[shape.indexOf(key)]` is the value itself (a data property = one reference, 4 B on ART/HotSpot compressed oops), or an `Accessor(get, set)` for an accessor property. No `Prop` per property any more. Dictionary-mode objects (`shape === Shape.DICT`, `dict: LinkedHashMap<Any, Prop>`) still use `Prop`.
- **Attributes live in the shape.** `Shape.flags[i]` has writable/enumerable/configurable/accessor bits of the i-th name. Two objects with the same names but other attributes have different shapes: changing an attribute (`defineProperty`, `freeze`, `seal`, `preventExtensions`-then-freeze) moves the object to another shape (a transition keyed by name and flags); anything the shape tree cannot hold (too many children, deleted names) goes to dictionary mode as before. Inline-cache hits read kind (data/accessor) and writability from the shape, so a cached store needs no per-object check.
- **Closures start with ready-made slots.** `Realm.makeClosure` uses three per-realm shapes (`length,name`; `+prototype`; the prototype object's `constructor`) and builds the slot array in one go (`arrayOf(length, name, prototype)`), small `length` numbers come from `Realm.SMALL_NUMBERS`. A plain `function` (closure, two slot arrays, prototype object) costs about 160 B, from about 264 B with its five `Prop`s.
- **Fetch bodies are not copied needlessly** (`net-prelude.js`): the native body becomes the Response's bytes directly, `clone()` shares them (nothing hands them out: `arrayBuffer()` and `blob()` copy), and a consumed Response drops its bytes.
- Rule kept: a JSObject subclass that overrides get/getOwnProperty/set calls `toDict()` (see NOTES-js-speed.md); `VM.loop` stays under 8000 bytes (`VmMethodSizeTest`).
- Diagnostics: `SOAK_OBJSTATS=1` (with `SOAK_SIZES_AT_DWELL=n`, `desktop/.../RetainSizes.kt`) prints slot-array use, dictionary objects, arrays, ArrayBuffers (with the reference chain of every one over 1 MB), Doubles, duplicate strings by length and the most repeated short ones, and the chain of every `byte[]` over 192 KB. Script: `/tmp/claude-0/obj/nyt-stats.sh <lib> <out> <dwell>` (not in the repo; it is `SOAK_SNAPS=<snap>/nyt SOAK_SITES=https://www.nytimes.com SOAK_DWELL=60 SOAK_DWELL_EVERY=60 SOAK_SIZES_AT_DWELL=3 SOAK_OBJSTATS=1 java -Xmx8g <add-opens flags> MemSoak x 1385 830 1 3`).

## Steps done
0. Measurements (above).
1. (8c853b0) values in slots, attributes in the shape, accessors as `Accessor`, IC hits from the shape, attribute-transition differential tests (`attrs.js`).
2. (15dee13) closure shapes and slots in one go; `SOAK_OBJSTATS`.
3. Fetch responses (see Design): found with `SOAK_OBJSTATS` on NYT: eight 6.2 MB `ArrayBuffer`s (48 MB, 10% of the live set) were Datadog RUM's reads of one 6.4 MB JSON response (`clone()` copy + `arrayBuffer()` copy + the Response's own copy, all kept alive by the `BODY` WeakMap value for as long as the Response object lived).

## Measurements after (this container; replay of the recorded NYT snapshot, MemSoak, live set after GC in MB)
The replay hydrates without end, so compare at equal times. Before = 5ed6934 (this session's re-run; the older run in "Measurements before" is 283/481/649/815).

| NYT replay | 3 s | 30 s | 60 s | 90 s |
|---|---|---|---|---|
| before (5ed6934), 3 GB heap | 249 | 454 | 619 | 772 |
| step 1 (8c853b0), 3 GB (earlier run) | 254 | 393 | 508 | 590 |
| steps 1+2 (15dee13), 3 GB | 245 | 378 | 483 | 586 |
| **all steps, 3 GB** | **238** | **348** | **431** | **513** |
| before, 512 MB heap | 280 | 444 (guard stopped the scripts) | 444 | 444 |
| **all steps, 512 MB heap** | 242 | 361 | 444 (guard) | 448 |

At 60 s with `SOAK_OBJSTATS` (8 GB heap): before 649 (older run), after steps 1+2 501, after all 422 (`Prop` 10 M objects / 246 MB gone, `byte[]` 104 -> 59 MB).

| other pages (3 GB, after load + 3 s) | before | after |
|---|---|---|
| BBC News | 169 | 160-161 |
| Wikipedia Cat (desktop) | 79 | 78 |

Allocation of the NYT load on `palladium-js` (LoadProfile, 2 runs each): 4118 / 4237 MB before, 4052 / 4012 MB after (-2 to -5%); BBC 1590-1628 before, 1573-1610 after (-1.5%). JsBench allocation: react render 200.7 -> 171.7 MB (-14%), classes and getters 100.8 -> 83.6 MB (-17%), closures 63.7 -> 61.2 MB, the rest equal.

## Speed (interleaved, same machine; noise on this container is +-5% between identical runs)
- JsBench geometric mean of time ratio after/before over six interleaved rounds: 0.98, 1.04, 1.00, 1.05, 1.00, 0.99 (about 1.01: no change within noise). Biggest single differences are both ways (property access 0.94-1.12, compile bundle 0.86, regex 0.79).
- NYT replay scripts ms: 16002 / 16000 before, 15941 / 15921 after. BBC replay scripts ms (nine interleaved runs each, first two of the new build outliers at 11.3 and 10.2 s): mean 9160 after / 9013 before, median 9038 / 9012: no change within noise.

## Correctness evidence
- Engine tests (630): all green twice with `--rerun` (the last after the fetch change), `-Pnoshapes` green (one run showed `WebFontPageTest.webFontChangesWidthAndRelayoutsOnce` fail while a benchmark ran next to it: timing; green on three reruns alone and in the clean full run), `JsFuzzTest -Pfuzz=2000` with seeds 11, 97 and 5 green, `:desktop:test` green, `VmMethodSizeTest` green.
- LoadProfile replays (`PROFILE_DOM`, `PROFILE_PNG`), before = 5ed6934 build, after = final build, each twice: MDN (with its module graph), Wikipedia Cat (mobile 412 px and desktop) and BBC: DOM after load and PNG byte-identical (BBC's "4 days ago" became "5 days ago" with midnight between my runs; a base re-run the same hour is identical). NYT: the DOM differs only in random ids, titles/`lang` order and ad iframes, as much between two runs of the same build (22 vs 16 diff lines base-vs-base2); PNG identical; script errors 3 (same three: geoedge `document`, vendor `_state`, React #418), unchanged.
- New tests: `attrs.js` differential (attribute transitions), `NetScriptTest.responseCloneAndBodyReadsStayIndependent`.

## Not verified here
ART (phone/tablet): only HotSpot was run. Object sizes differ a little (ART has no compressed-oops layout the same way; slot references are 4 B on both). The live NYT site answers 403 from this container: all NYT numbers are from the recorded snapshot, whose fetches reply instantly; real hydration will be slower and the numbers at a given time lower.

## Next (measured at 60 s, 422 MB live; each is 2-3%, none done)
- `JSArray.dense` as `ArrayList`: 409 K arrays x (24 B ArrayList + 8 B `sparseLength` long) = about 13 MB; an inline `Object[]` + size touches 43 call sites and the VM's hot paths.
- Slot arrays: 11.2 M slots allocated, 7.7 M used (growth 4 -> 8 -> 16 and exact sizes for literals/closures): about 14 MB of unused refs; finer growth steps would save perhaps half.
- `JSObject` is 40 B (proto, shape, slots, dict, host, privates + 2 flags); 32 B needs both `dict` and `privates` out of the object (about 16 MB). Needs a design for private names.
- Boxed `Double`: 543 K (12 MB), 157 K of them integral -1..255; a cache needs every boxing site changed (the VM loop has no byte budget left for it).
- Duplicate strings: 636 K duplicate objects (about 30 MB with headers) but spread thin (largest group 18 K `"bound ws"`); JSON.parse value interning is the likeliest first step.
- Page-specific: module source text is kept for `Function.prototype.toString` (about 25 MB for 360 modules), Datadog's XHR bookkeeping holds 256 KB strings in 16 objects.
