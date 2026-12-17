#!/usr/bin/env bash
# Prints the signing certificate of an APK so you can compare it with the published fingerprint.
#   tools/print-apk-cert.sh path/to/app.apk
set -euo pipefail
APK="${1:?usage: print-apk-cert.sh app.apk}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
APKSIGNER="$(ls -1 "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$APKSIGNER" ] || { echo "apksigner not found under $SDK/build-tools"; exit 1; }
"$APKSIGNER" verify --verbose --print-certs "$APK" 2>&1 | grep -v "^Picked up" | grep -E "Verifies|Verified using|certificate (DN|SHA-256)"
