#!/bin/bash
# Replays recorded pages (SNAP dirs) and prints one line per page: script time, forced layouts, longest callbacks, MB allocated by the script thread, GCs.
# Usage: pagebench.sh <snap-root> [runs] [site...]   (record first: SNAP=<root>/<site> java ... LoadProfile <url> 1385)
# Env: LIB (default desktop/build/install/desktop/lib), PROFILE_THROTTLE passes through.
ROOT=$1; RUNS=${2:-1}; shift 2
LIB=${LIB:-desktop/build/install/desktop/lib}
declare -A URL=( [bbc]=https://www.bbc.com/news [wiki]=https://en.m.wikipedia.org/wiki/Cat [guardian]=https://www.theguardian.com/international [react]=https://react.dev/ )
SITES=${@:-bbc wiki guardian react}
for s in $SITES; do for i in $(seq $RUNS); do
  out=$(SNAP=$ROOT/$s PROFILE_ENGINE=1 timeout 300 java -Xmx2g -cp "$LIB/*" app.palladium.desktop.LoadProfile ${URL[$s]} 1385 1 2>&1)
  sc=$(grep -o "scripts [0-9]* ms ([0-9]* forced layouts [0-9]* ms" <<<"$out" | head -1)
  slow=$(grep -o "slow timer: [0-9]* ms" <<<"$out" | grep -o "[0-9]*" | sort -nr | head -3 | tr '\n' ' ')
  alloc=$(grep -o "allocated by palladium-js[^:]*: [0-9]* MB" <<<"$out" | head -3 | tr '\n' ';')
  gc=$(grep -o "[0-9]* GCs [0-9]* ms" <<<"$out" | head -1)
  err=$(grep -o "[0-9]* errors" <<<"$out" | head -1)
  echo "$s run$i: $sc | longest callbacks: $slow | $alloc | $gc | $err"
done; done
