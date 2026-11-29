#!/usr/bin/env bash
# Runs the unit tests of the self-update logic (UpdateCore: version compare, version.json, schedule, download + SHA-256)
# on a plain JVM; no Android and no TV needed. Needs a JDK 17 (JAVA_HOME, or D:\Claude\_tools\android-build\jdk17).
set -euo pipefail
cd "$(dirname "$0")"
if [ -z "${JAVA_HOME:-}" ] && [ -x /d/Claude/_tools/android-build/jdk17/bin/javac.exe ]; then JAVA_HOME=/d/Claude/_tools/android-build/jdk17; fi
J="${JAVA_HOME:+$JAVA_HOME/bin/}"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
"${J}javac" -nowarn -encoding UTF-8 -d "$OUT" app/src/io/cleanyourtv/ui/UpdateCore.java test/io/cleanyourtv/ui/UpdateCoreTest.java
# Windows: the local test server needs a folder for its internal sockets (jdk.net.unixdomain.tmpdir), or HttpServer.create fails.
# The path must be short (Windows limits a socket path to about 100 characters), so a folder inside out/.
mkdir -p out/test-tmp
TMPW="$(cd out/test-tmp && { pwd -W 2>/dev/null || pwd; })"
"${J}java" -Djdk.net.unixdomain.tmpdir="$TMPW" -cp "$(cd "$OUT" && { pwd -W 2>/dev/null || pwd; })" io.cleanyourtv.ui.UpdateCoreTest
