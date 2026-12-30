#!/usr/bin/env bash
# Local check for the download failure classifier
# (app/src/main/java/com/playerbrowser/app/player/DownloadFailure.kt).
#
# Builds real Media3 exception objects - the ones a failed download ends with -
# and checks the code each is given ([dl:http:403], [dl:timeout:read], ...), that
# the failing host is reported without its query string, and the tag / hint text.
# Expected last line: "<n> checks, 0 failed".
#
# Not part of the Gradle build. Needs a JDK, the Kotlin command-line compiler
# (github.com/JetBrains/kotlin/releases, kotlin-compiler-1.9.24.zip) and the
# app's dependency classpath: media3-common and media3-datasource (classes.jar
# out of each .aar), guava, kotlinx-coroutines-core, kotlin-stdlib, and an
# android jar that can actually run - org.robolectric:android-all, not the SDK's
# android.jar, whose methods only throw. Entries are separated the way the
# platform's java expects (";" on Windows, ":" elsewhere).
#
#   debug-tools/download-failure-check/run.sh /path/to/kotlinc/lib "<classpath>"
set -euo pipefail
KC="${1:?usage: run.sh <kotlinc lib dir> <dependency classpath>}"
CP="${2:?usage: run.sh <kotlinc lib dir> <dependency classpath>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
if command -v cygpath >/dev/null 2>&1; then
  KC="$(cygpath -m "$KC")"; HERE="$(cygpath -m "$HERE")"; REPO="$(cygpath -m "$REPO")"; SEP=";"
else
  SEP=":"
fi
SRC="$REPO/app/src/main/java/com/playerbrowser/app"
OUT="$(mktemp -d)"
[ "$SEP" = ";" ] && OUT="$(cygpath -m "$OUT")"
trap 'rm -rf "$OUT"' EXIT
java -Xmx2g -cp "$KC/kotlin-compiler.jar" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-reflect -jvm-target 17 -nowarn -cp "$CP" -d "$OUT" \
  "$SRC/player/DownloadFailure.kt" "$SRC/network/DebugLog.kt" "$HERE/DownloadFailureCheck.kt"
java -cp "$OUT$SEP$CP" com.playerbrowser.app.player.DownloadFailureCheckKt
