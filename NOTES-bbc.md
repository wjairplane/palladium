# BBC hang notes (remove before merging)
- Inherited 3 commits: tests pass (:engine:test ok at 3cb0a59).
- bbc.com reachable (HTTP 200). On 3cb0a59, build 20261110-133831, widths 412/1385, with 120 s budget: no non-terminating timer; slowest timers 2-3.6 s, finish. One default-budget (2.5 s?) run at 412 killed a timer at ec/13ad5orspgznk.js (slow, not a hang).
- TODO: base 57c461f comparison, conformance test extension, real pages.
