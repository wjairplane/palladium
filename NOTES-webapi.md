# Web API gaps exposed by MDN and NYT: running notes

Branch `claude/vibrant-pascal-rjo805`. Hand-over file: kept current at every commit (done, next, decisions, known gaps).
Replays: `SNAP=/tmp/claude-0/snap2/{mdn,nyt}` (recorded with the module-loader build), BBC and Wikipedia from `/tmp/claude-0/snap/{bbc,wiki}`;
`SNAP_MISS_LOG=1` (new, desktop `Snapshot`) prints every request the snapshot lacks.

## Step 1: reproduction and root causes (base e99e037)

MDN (`/en-US/docs/Web/JavaScript`): 1 error.
- `document.createTreeWalker is not a function` (static/client/4585...js): missing API. (`customElements` is not reached yet: the script dies first.)

NYT home: 9 errors in a replay, 7 in a live load. Each cause:
| # | error | cause |
|---|---|---|
| 1-3 | `Cannot read properties of undefined (reading 'cloneNode')` (inline#11, #12, #14) | `HTMLTemplateElement.content` is undefined (NYT's embed hydration does `tmpl.content.cloneNode(true)`). Missing API |
| 4 | geoedge `grumi-ip.js`: `reading 'document'` of undefined | `iframe.contentWindow` of a script-created `about:blank` iframe is undefined (it does `r.contentWindow.document`). Missing API (iframe browsing contexts) |
| 5 | `reading 'apply'` (inline#6:32) | `var a = window.reportError; window.reportError = function(){... a.apply(null, e)}`: `window.reportError` does not exist. Missing API, NOT an engine bug |
| 6 | `reading '_state'` (vendor chunk, zen-observable) | Replay artifact: the CORS preflight `OPTIONS samizdat-graphql.nytimes.com/graphql/v2?...UserQuery` is not in the snapshot, the XHR fails, and the library registered `SubscriptionObserver.error` as a bare event listener, so `this` is the XHR. A real browser gives the same TypeError when that request fails. Not present in a live load |
| 7 | `new URL("sveltekit-internal://")` Invalid URL | `URL` accepts only special schemes |
| 8 | `customElements is not defined` | missing API |
| 9 | warp.media.net `clientag.js`: RangeError Maximum call stack (unhandled rejection) | replay only so far, not yet diagnosed |
| 10 | launchpad.privacymanager.io: `reading 'country'` of null | replay only; its geo lookup is not in the snapshot (not diagnosed further) |

No engine bug (wrong semantics for valid JS) found among the `_state`/`apply` errors, so no differential case came out of step 1.

## Coordinator priorities (device results for e99e037, received during step 4)
1. TOP: NYT shows content while loading, then goes white when the load finishes (page stays 36450 px tall). Reproduce in replay (PNG at first paint and after settle, 1385 px), find which script empties/hides the content. Suspects: `reading 'apply'` (React failed hydration clearing root?), `cloneNode` x3, `customElements`, URL, geoedge `reading 'document'`, warp.media.net stack overflow in a promise then-chain (compare with Node: our stack limit or thenable handling?). Goal: content stays visible.
2. NYT memory/time on device: heap 511/512 MB, 15 GCs = 6073 of 8242 ms, 3198 timers pending at load end (879 earlier), 13 style passes over 5950 elements 1833 ms with 6797 rules. Find what holds memory (module sources/ASTs? timer closures? style data?) with MemSoak/heap histogram, fix what is cheap, report the rest; find why thousands of timers pile up.
3. MDN: after TreeWalker/custom elements render at 1385 px, compare with what the page should show (sidebar, header menus, code examples, In this article); say what is still missing (shadow DOM).
Do not regress: BBC (63 run, 0 errors), Wikipedia, timeanddate.

## NYT blank page: diagnosed (priority 1)
Reproduced in the replay (nyt-before.png fully white; `#app` empty in the DOM dump). Tracer injected with PROFILE_PATCH + `PROFILE_LOG=1` (console lines are hidden otherwise): React's `Qc` (vendor chunk, `clearContainer`) sets `#app.textContent = ''` when the root is unmounted after an uncaught render error. Cause chain on the base build: a render threw (`ReferenceError: HTMLMetaElement is not defined` in useMessageSelection chunk: `n instanceof HTMLMetaElement`; the module only runs now that modules load) -> React reports it through `window.reportError`, whose NYT wrapper does `a.apply(null, e)` with `a = window.reportError` captured at load = undefined (the `apply` TypeError) -> the root is unmounted -> blank. Fixes: `window.reportError`, all HTMLxxxElement interface objects (HTMLMetaElement and ~40 more), `Element.attributes` (Attr objects), `meta.content`. After: `#app` keeps its content and the PNG shows the front page. The three `cloneNode` errors were `template.content`.
Other suspects: `customElements`/URL fixed (steps 2, 4); geoedge `reading 'document'` = `iframe.contentWindow` undefined (not fixed yet); warp.media.net RangeError: see below.

## State
- [x] Step 1 reproduction
- [x] Step 2 URL/URLSearchParams: `net/WhatwgUrl.kt` is the WHATWG basic URL parser (all states, state override for the setters, domain/IPv4/IPv6/opaque hosts, percent-encode sets, serialization); `WebApis.kt` wraps it (`URL`, `URL.canParse`, `URL.parse`, `searchParams` linked both ways) and `URLSearchParams` is rewritten (form-urlencoded byte serializer/parser, iterable/record/pairs init, `has/delete(name, value)`, `size`, stable sort). Differential: `UrlTest` + `js/url.js`/`url.expected` (312 lines made by Node 22: 150+ absolute URLs, 60 relative cases, 100 setter cases, searchParams linkage, URLSearchParams); all equal. Known differences: hosts use java.net.IDN (IDNA2003: `faß.de` becomes `fass.de`, UTS46 keeps ß), not tested; a label over 63 chars with non-ASCII fails; the node `^` in a path stays unencoded (as Node 22) while userinfo encodes it. `UrlUtil.resolve` (resource loading, `<a>`, `location`) still uses java.net.URI, unchanged.
- [x] Step 3 `js/dom/Traversal.kt`: `NodeFilter`, `TreeWalker`, `NodeIterator` (spec algorithms; a NodeIterator survives removals through `Document.removalListener`, held weakly), `createTreeWalker`, `createNodeIterator`. `TraversalTest` (8 tests, expected values worked out from the DOM Standard by hand: Node has no DOM, jsdom could not be installed here, so this is NOT a differential test). Also found in step 1 and fixed here: `<template>` contents (`Element.templateContent`; the parser moves what is inside a template into it, so the page never queries, lays out or runs it; also templates in `<head>` and table rows inside templates), `DocumentFragment` as a ParentNode (own prototype: children, querySelector[All], getElementById, append, prepend...), `ChildNode.remove` on text/comment nodes, `window.reportError`. `TemplateTest` (5 tests). Deviation: template contents share the page's `Document` (no inert owner document).
- [x] Step 4 (without Shadow DOM) `js/dom/CustomElements.kt`: `customElements.define/get/getName/whenDefined/upgrade`, `HTMLElement` constructible by subclasses (construction stack, so `new`, `createElement`/`createElementNS`, parser elements upgraded at `define()`, upgrade on insertion into the document, `cloneNode`/`importNode` upgrades), `connectedCallback`, `disconnectedCallback`, `attributeChangedCallback` + `observedAttributes`, `:defined`, errors in constructors/callbacks reported not thrown, reactions run synchronously after the DOM operation (batched for fragments/innerHTML) with a queue per running reaction. Also added: `document.importNode/adoptNode`, `Node.isConnected/getRootNode`, `replaceChild`/`outerHTML` order (remove then insert). NOT built: customized built-ins (`{extends}` throws NotSupportedError, `is=` ignored), `adoptedCallback` (one document), form-associated elements/ElementInternals, attachShadow (see below). `CustomElementsTest` (8 tests). Engine tests: 447 pass.
- [ ] Step 5 four-page before/after

## Before numbers (replay, this container)
| page | scripts | errors | script ms |
|---|---|---|---|
| MDN | 6 run | 1 | 1023 |
| NYT | 52 run | 9 | 9944 |
