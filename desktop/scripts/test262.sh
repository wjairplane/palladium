#!/bin/sh
# Runs the test262 conformance suite (see NOTES-test262.md). Needs `gradlew :desktop:installDist` first.
# T262_ROOT = a test262 checkout at the commit in desktop/test262/COMMIT (default /home/user/test262).
exec java -Xmx512m -cp "$(dirname "$0")/../build/install/desktop/lib/*" app.palladium.desktop.Test262 --root "${T262_ROOT:-/home/user/test262}" "$@"
