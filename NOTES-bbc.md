# BBC hang notes (remove before merging)
- Inherited 3 commits: tests pass (:engine:test ok at 3cb0a59).
- bbc.com reachable (HTTP 200). On 3cb0a59, build 20261110-133831, widths 412/1385, with 120 s budget: no non-terminating timer; slowest timers 2-3.6 s, finish. One default-budget (2.5 s?) run at 412 killed a timer at ec/13ad5orspgznk.js (slow, not a hang).
- TODO: base 57c461f comparison, conformance test extension, real pages.
- Base 57c461f vs now on BBC: base also has no hang (one 412 run killed a slow timer at 2.5 s budget; hydration dies earlier, 10 timers pending vs 210 now).
- control2.js/expected (90 cases vs Node 22): all pass except sloppy mapped `arguments` aliasing (not implemented, left as known gap).
- Real pages base vs now (412 wide): wikipedia Cat, HN, react.dev, nextjs.org: 0 budget kills, same errors (nextjs: ReadableStream undefined, both). BBC render PNG byte-identical (Render does not run live timers).
- Tests 328 pass x2. JsBench equal within noise. BBC hang not reproduced; unresolved.
