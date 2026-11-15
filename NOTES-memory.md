# Memory: pages left behind after navigation (NYT/MDN then other sites)

Branch `claude/vibrant-pascal-rjo805`. Hand-over file, kept current at every commit.

## Problem
Device log (512 MB heap, one tab): "low N MB since the last load" climbed 24 -> 259 -> 342 -> 370 MB over NYT, BBC, Wikipedia, timeanddate: something of an earlier page stayed reachable.

## Method
- `MemSoak` (desktop) visits several sites in ONE `Tab` (the app's path: `Tab.load` replaces the `Page`, old one `shutdown()`), JS on, forced GC and `used()` after every load. New: `SOAK_SNAPS=dir1:dir2:...` replays several recorded snapshots in one `HttpClient` (`Snapshot.installMulti`), so the five sites can be visited offline. `SOAK_SITES` lists the URLs (NYT's snapshot key is `https://www.nytimes.com` without a slash; Wikipedia's is `en.m.wikipedia.org/wiki/Cat`; timeanddate has no snapshot here).
- Script: `/tmp/claude-0/soak/run.sh` (java -Xmx512m, settle 3 s). Retaining path: `SOAK_PATH=1` (RefPath by reflection from every engine static, needs the `--add-opens` flags, see MemSoak/RefPath) after a NYT -> BBC visit.
