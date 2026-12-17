#!/usr/bin/env bash
# Signs an UNSIGNED release APK with your production key, on your own computer.
#
#   tools/sign-apk.sh <unsigned.apk> <path/to/maxcloner-release.jks> [output.apk]
#
# Build the unsigned APK first:  ./gradlew assembleRelease -Pmcb.unsigned=true
# The password is typed at a hidden prompt and handed to apksigner through the environment.
set -euo pipefail
IN="${1:?usage: sign-apk.sh unsigned.apk keystore.jks [out.apk]}"
KS="${2:?usage: sign-apk.sh unsigned.apk keystore.jks [out.apk]}"
OUT="${3:-${IN%.apk}-signed.apk}"
ALIAS="${MCB_KEY_ALIAS:-maxcloner-release}"
[ -f "$IN" ] || { echo "No such file: $IN"; exit 1; }
[ -f "$KS" ] || { echo "No such keystore: $KS"; exit 1; }
[ "$IN" != "$OUT" ] || { echo "Output must differ from input."; exit 1; }
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
[ -n "$BT" ] || { echo "Android build-tools not found under $SDK"; exit 1; }

read -rsp "Key password for $(basename "$KS"): " MCB_STOREPASS; echo
export MCB_STOREPASS
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"; unset MCB_STOREPASS' EXIT

"$BT/zipalign" -p -f 4 "$IN" "$TMP/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias "$ALIAS" \
  --ks-pass env:MCB_STOREPASS --key-pass env:MCB_STOREPASS \
  --out "$OUT" "$TMP/aligned.apk"
"$BT/apksigner" verify --verbose --print-certs "$OUT" 2>&1 | grep -v "^Picked up" | grep -E "Verifies|Verified using|certificate (DN|SHA-256)"
echo "Signed APK: $OUT"
echo "Compare the SHA-256 above with the fingerprint you published. It must be identical for every release."
