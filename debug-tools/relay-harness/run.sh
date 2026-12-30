#!/usr/bin/env bash
# Local check for the pure-JVM half of the Cast phone relay
# (app/src/main/java/com/playerbrowser/app/cast/relay/{RelayHttp,HlsRelayRewriter,RelayServer}.kt).
#
# Compiles those three files with this harness and drives the server over real
# loopback sockets with a fake upstream: playlist rewriting, the variant filter,
# range requests, HEAD/OPTIONS, signature rejection, session eviction.
# Expected last line: "<n> checks, 0 failed".
#
# Not part of the Gradle build. Needs a JDK and the Kotlin command-line compiler
# (github.com/JetBrains/kotlin/releases, kotlin-compiler-1.9.24.zip):
#
#   debug-tools/relay-harness/run.sh /path/to/kotlinc/lib
set -euo pipefail
KC="${1:?usage: run.sh <kotlinc lib dir>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
if command -v cygpath >/dev/null 2>&1; then
  KC="$(cygpath -m "$KC")"; HERE="$(cygpath -m "$HERE")"; REPO="$(cygpath -m "$REPO")"; SEP=";"
else
  SEP=":"
fi
SRC="$REPO/app/src/main/java/com/playerbrowser/app/cast/relay"
OUT="$(mktemp -d)"
[ "$SEP" = ";" ] && OUT="$(cygpath -m "$OUT")"
trap 'rm -rf "$OUT"' EXIT
java -cp "$KC/kotlin-compiler.jar" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-reflect -jvm-target 17 -nowarn -d "$OUT" \
  "$SRC/RelayHttp.kt" "$SRC/HlsRelayRewriter.kt" "$SRC/RelayServer.kt" "$HERE/RelayHarness.kt"
java -cp "$OUT$SEP$KC/kotlin-stdlib.jar" com.playerbrowser.app.cast.relay.RelayHarnessKt
