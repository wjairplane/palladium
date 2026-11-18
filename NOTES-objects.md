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
(filled in as the steps land: see "Steps done")

## Steps done
0. Measurements (this file).

## Next / risks
See below as it develops.
