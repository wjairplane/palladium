# Shadow DOM: running notes

Branch `claude/vibrant-pascal-rjo805`, base 8550d96. Goal: real, scoped Shadow DOM so developer.mozilla.org's Lit components (`mdn-*`: search,
theme and user-menu buttons, dropdowns, language switcher) work and `CSSStyleSheet is not defined` goes away.
Hand-over file: kept current at every commit (done, next, design, known gaps).

## State
- [x] Step 1 DOM: `Element.attachShadow`, `shadowRoot`, `ShadowRoot` (`dom/Dom.kt`; a `DocumentFragment` subclass with `host`, `mode`, `delegatesFocus`, `slotAssignment`, `innerHTML`, queries), `getRootNode({composed})`, `isConnected` through hosts, declarative shadow DOM in the parser.
- [x] Step 2 slots: named/default slots, fallback content, `assignedNodes({flatten})`, `assignedElements`, `assignedSlot`, `slotchange`, `slot`/`name` properties.
- [x] Step 3 rendering: style, box building and painting walk the flat tree (`Node.flatChildren()`); hit testing finds elements in shadow trees; invalidation.
- [x] Step 4 style scoping: `<style>`/`<link>` in a shadow root scoped to it; `:host`, `:host()`, `:host-context()`, `::slotted()`, `::part()`; UA rules still apply everywhere.
- [x] Step 5 `CSSStyleSheet` constructor (`replace`, `replaceSync`, `insertRule`, `deleteRule`, `cssRules`), `adoptedStyleSheets` on Document and ShadowRoot (one live array each; `push`/`pop`/`shift`/`unshift`/`splice`/`sort`/`reverse`/`fill`/`copyWithin` and assignment tell the engine; `arr[i] = x` and `arr.length = n` are not observed)
- [x] Step 6 events: path with retargeting, `composed`, `composedPath()` (open and closed roots), `relatedTarget`, UA clicks composed, at-target phases as the modern DOM has them (capture listeners in the capture pass)
- [x] Step 7 (so far) `Element.hasAttributes/toggleAttribute/get|set|remove|hasAttributeNS`; a function with its own `toString` is converted through it (`JS.toStringSafe`: MDN's l10n returns such functions and Lit printed `function n`). MDN now loads with 0 script errors.
- [x] Step 8 "In this article" black box: diagnosed and fixed. Cause: `box-shadow: -2px 0 0 var(--color-border-primary)` on the TOC links (`.reference-toc a`, a 2 px bar at the link's left edge). `Painter` drew the outer shadow's whole shape, also under the transparent border box, so each link became a black block. Outer shadows are now clipped out of the border box (`Painter.outerShadow`; CSS Backgrounds 3). It was a pre-existing paint bug, not related to Shadow DOM; it changes every page with a box-shadow on a transparent box (intended).
- [x] Also found through MDN once its components rendered: (a) the header's menu sat 380 px too low: the children of a `display: contents` box were built with the contents box's style as parent style, so a child of a grid (here `mdn-user-menu`, now with content) was not blockified into a grid item; (b) `<dialog>` had no API (`open`, `show`, `showModal`, `close`, `returnValue`, `close` event; a modal is fixed and centred by the UA sheet); (c) `select()`/`setSelectionRange()` were missing.

## Design
- Tree structure: a `ShadowRoot` has `parent == null`; its `host` is reached through the field. So selectors, `contains`, `descendants()`, `document.querySelector` and the like never cross it; `isConnected`, `getRootNode`, event paths and the flat tree do (`Node.composedParent()`, `treeRoot()`, `composedRoot()`, `Element.deepDescendants()`).
- Flat tree: `Node.flatChildren()` is the one place that says what is below a node for style, box building and painting: a host shows its shadow root's children, a `<slot>` its assigned nodes (else its own children as fallback), everything else its children. Costs one field read on a page without shadow DOM. A light child that no slot takes is not in the flat tree: not styled, no box.
- Slot assignment (`ShadowRoot.refresh`) is computed when asked and kept while `Document.version` is unchanged; first slot with a name in tree order takes the nodes with that `slot` value. `slotchange` is worked out in a microtask after DOM changes (`ShadowApis.fireSlotChanges`) by comparing with the last assignment of each root.
- Style scoping: `StyleEngine` keeps the document's rules in `main`/`pseudos` and each shadow root's in `scoped[root]` (a pair of indexes). With `Document.shadowCount == 0` (no shadow root ever attached) `collectRules` is the old code. Otherwise an element is matched by the UA's rules, by the rules of its own tree (the document's or its root's), plus: a host by its root's `:host` rules, a node a host's slot takes by that root's `::slotted()` rules, a part by the `::part()` rules of the tree its host is in. `Selector` got `Comb.SLOT` and `Comb.PART` (the parser splits `a::slotted(b)` into `a`, SLOT, `-slotted(b)`), `MatchContext.scope` (the root whose rule is matched; `:host` is the element that has it) and the `:host` step across a shadow root in descendant/child combinators.
- Cascade between contexts: `Indexed.level`/`Match.level` between the specificity and the order: normal declarations of the outer context (document rules on a host, `::part()`) beat inner ones (`:host`, `::slotted`), important ones the other way round, inline style on top.
- Sheets: `Page.scopedSheets()` collects each reachable root's `<style>`, stylesheet `<link>`s (fetched on demand, relayout on arrival) and adopted sheets into `ScopedSheet`s that go to `Pipeline.layout(..., scoped)`; `StyleCache` compares them. `Pipeline.embeddedStyles` does the same for `<style>`s (tests, `layoutHtml`).
- Restyle: incremental as before. A first version fell back to a full restyle on any page with a shadow root; NYT (some shadow roots) then styled 101k elements instead of 21k (9.3 s vs 1.8 s), so `restyle` now marks the host's whole flat subtree dirty for changes that can alter the flat tree (a `slot`/`name` attribute, nodes inserted or removed under a host or in a shadow tree), and token invalidation (`below`) searches shadow-including descendants. Not worked out: `:has()` ancestors do not climb out of a shadow tree to its host.

## Known gaps
- Slot assignment `manual` (`slot.assign()`) is stored but treated as `named`.
- `::part()` only through one level (no `exportparts`, no `::part()` on a nested host's parts); `::slotted()` takes one compound; `::slotted` of a slot assigned to a slot of another tree matches only the first assignment.
- `delegatesFocus` is stored and read back; focus is not tracked per tree (`document.activeElement` is the body, `shadowRoot.activeElement` is null).
- `:host(:hover)`-style dynamic states on a host follow the flat tree (`flatContains`), `:focus-within` too, but `focus` is not tracked into shadow trees.
- `ShadowRoot.cloneNode` is unsupported; `clonable`/`serializable` are stored only; `getHTML({serializableShadowRoots})` ignores shadow roots.

## Tests (steps 1-6)
`ShadowDomTest` (10), `ShadowRenderTest` (12), `ConstructedSheetTest` (3), `ShadowEventsTest` (10), `LitStyleComponentTest` (3: a Lit-style component end to end with layout, scoped style, slot, composed event and painted text). Node has no DOM: expected values are derived from the DOM / HTML / CSS Scoping / CSSOM standards by hand, not recorded from Node or from this engine. Engine suite: 489 tests, all green.

## Behaviour changes outside shadow DOM
- Event dispatch now follows the modern DOM at the target: capture listeners of the target run in the capture pass, the others in the bubble pass (before: all in registration order at the target). A bubbling-less event at the document now reaches nothing above it; `window` is in the path of events at the document or below it (as before).

## MDN known gaps after this (1385 px, replay)
- The sidebar ad (`mdn-placement-sidebar`) is wider than its column and runs off the right edge; not diagnosed (layout of the ad's shadow content, a live third-party ad: `snap4` has the one drawn when it was recorded).
- The search modal opens and shows its input; results need `search-index.json` (recorded in the replay); typing is not simulated.

## Measurements (replays, this container, noisy; base 8550d96, "new" = 36a33bf; interleaved base/new x2)
| page | base | new |
|---|---|---|
| MDN 1385 (snap4 vs snap3) | 6 scripts, 1 error (`CSSStyleSheet`), 13 components fail; style 1 pass/1327 elements; scripts 1.0-1.3 s | 6 scripts, 0 errors, components render; style 13-14 passes/12.6-14 k elements, 0.36-0.39 s; scripts 1.7-1.9 s (more code runs) |
| NYT | 56 found, 3 script errors, 360 module files, style 41-43 passes/21 k elements 2.3-3.6 s | 58 found (2 more scripts), 3 errors, same; style 41 passes/21 k elements 2.5-4.6 s (noise), pending timers 128 vs 1650 (not investigated) |
| BBC News (1385) | 0 script errors, style 32 passes/6.8 k 0.33 s | same errors; 0.34-0.41 s |
| Wikipedia Cat (412) | 0 errors; one run in each build draws a CentralNotice banner (random) | 0 errors |
`jsbench.sh` interleaved x2: geometric mean new/base 0.92, 0.92. LayoutBench BBC/Wikipedia: style, boxes and layout within noise. Full engine suite: 493 tests, all green (PageReleaseTest and CompiledCodeMemoryTest included).
PNG renders: BBC/Wikipedia differ from before only where a box-shadow sat under a transparent box (intended, `Painter.outerShadow`). MDN before/after PNGs: /tmp/claude-0/sd/final/mdn-{1385,411}-{before,after}.png (not in the repo).
MDN taps (PROFILE_TAPS, 1385 px): search button opens the search modal (dialog shows its input), theme button opens its Light/Dark/OS menu, header dropdown tap runs its handlers (DOM changed in each). MDN at 411 px: 0 errors, but the page lays out wider than the viewport (text cut on the right; the sidebar toggle, theme and language buttons are new there): not diagnosed.
