#!/usr/bin/env bash
# Creates the production signing key for MaxCloner ON YOUR OWN COMPUTER.
#
#   tools/generate-release-key.sh [output-dir]      (default: ~/maxcloner-keys)
#
# - The key is written OUTSIDE the git checkout (the script refuses a path inside any git repository).
# - Passwords are typed at a hidden prompt and passed to keytool through the environment, never on the
#   command line, so they do not appear in `ps` or shell history. Nothing is written to a file in the repo.
# - One key for the whole life of the app: every future update must be signed with it.
set -euo pipefail

OUT="${1:-$HOME/maxcloner-keys}"
ALIAS="maxcloner-release"
FILE="$OUT/maxcloner-release.jks"

command -v keytool >/dev/null || { echo "keytool not found: install a JDK (17 or newer)."; exit 1; }

mkdir -p "$OUT"
OUT_ABS="$(cd "$OUT" && pwd -P)"
if git -C "$OUT_ABS" rev-parse --show-toplevel >/dev/null 2>&1; then
  echo "REFUSED: $OUT_ABS is inside a git repository ($(git -C "$OUT_ABS" rev-parse --show-toplevel))."
  echo "Choose a folder outside every repository, e.g. ~/maxcloner-keys"
  exit 1
fi
if [ -e "$FILE" ]; then
  echo "REFUSED: $FILE already exists. Never overwrite the production key."
  echo "If you really want a second key, choose another output directory."
  exit 1
fi
chmod 700 "$OUT_ABS"

read -rsp "Choose a key password (min 12 characters): " PW1; echo
read -rsp "Repeat the password: " PW2; echo
[ "$PW1" = "$PW2" ] || { echo "Passwords differ."; exit 1; }
[ "${#PW1}" -ge 12 ] || { echo "Password too short (min 12)."; exit 1; }

read -rp "Your name or organisation (shown in the certificate): " CN
CN="${CN:-MaxCloner}"

export MCB_STOREPASS="$PW1"
# RSA 4096, valid ~30 years. Store and key password are the same (simplest to back up correctly).
keytool -genkeypair -v \
  -keystore "$FILE" -alias "$ALIAS" \
  -keyalg RSA -keysize 4096 -validity 10950 \
  -dname "CN=$CN, O=MaxCloner" \
  -storepass:env MCB_STOREPASS -keypass:env MCB_STOREPASS >/dev/null
chmod 600 "$FILE"

echo
echo "Key created: $FILE"
echo "Alias:       $ALIAS"
echo
echo "Certificate SHA-256 fingerprint (publish this in your README so users can verify your APKs):"
keytool -list -v -keystore "$FILE" -alias "$ALIAS" -storepass:env MCB_STOREPASS | grep -E "SHA256:" | sed 's/^ *//'
unset MCB_STOREPASS PW1 PW2

cat <<MSG

NEXT STEPS (do them now, before using the key):
  1. Back the file up in at least TWO places (see docs/SIGNING_KEY_GUIDE_TH.md).
  2. Store the password in a password manager. Losing either file or password = you can never update
     the app for existing users again.
  3. Never commit the .jks or the password to GitHub. tools/check-secrets.sh will refuse such a commit.
  4. Put the key path/password in keystore.properties (gitignored) for local builds, and in GitHub
     "Secrets" for CI (KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS) -- Secrets only, never files.
MSG
