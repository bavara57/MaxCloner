#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/../.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT HUP INT TERM
javac -d "$out" Bcore/src/main/java/top/niunaijun/blackbox/core/system/ProfileProcessIndex.java tools/tests/ProfileProcessIndexTest.java
java -cp "$out" top.niunaijun.blackbox.core.system.ProfileProcessIndexTest
