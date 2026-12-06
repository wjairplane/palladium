#!/bin/bash
# Alternates two builds on one replayed page (the machine's speed drifts over minutes, so only interleaved runs compare): abpage.sh <snap-root> <site> <runs> <libA> <libB>
ROOT=$1; SITE=$2; RUNS=$3; A=$4; B=$5
declare -A URL=( [bbc]=https://www.bbc.com/news [wiki]=https://en.m.wikipedia.org/wiki/Cat [guardian]=https://www.theguardian.com/international [react]=https://react.dev/ )
for i in $(seq $RUNS); do for L in $A $B; do
  out=$(SNAP=$ROOT/$SITE PROFILE_ENGINE=1 timeout 300 java -Xmx2g -cp "$L/*" app.palladium.desktop.LoadProfile ${URL[$SITE]} 1385 1 2>&1)
  ms=$(grep -o "scripts [0-9]* ms ([0-9]* forced layouts [0-9]* ms" <<<"$out" | head -1 | grep -o "[0-9]*" | tr '\n' ' ')
  slow=$(grep -o "slow timer: [0-9]* ms" <<<"$out" | grep -o "[0-9]*" | sort -nr | head -3 | tr '\n' ' ')
  mb=$(grep -o "allocated by palladium-js[^:]*: [0-9]* MB" <<<"$out" | head -1 | grep -o "[0-9]* MB")
  echo "$(basename $(dirname $L/x))/$(basename $L) $SITE: scripts,forced: $ms| callbacks: $slow| $mb"
done; done
