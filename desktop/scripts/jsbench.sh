#!/bin/bash
# JsBench with the settings used for the numbers in NOTES-js-speed.md (fixed heap, parallel GC: less run-to-run noise). Args pass through.
LIB=${LIB:-desktop/build/install/desktop/lib}
exec java -Xms1g -Xmx1g -Xmn600m -XX:+UseParallelGC -cp "$LIB/*" app.palladium.desktop.JsBench "$@"
