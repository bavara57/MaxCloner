#!/usr/bin/env bash
# Refuses to commit signing keys, keystores, passwords or private keys.
#   tools/check-secrets.sh            check the files staged for commit (used by the pre-commit hook)
#   tools/check-secrets.sh --all      check every tracked file
set -uo pipefail
cd "$(git rev-parse --show-toplevel)"
if [ "${1:-}" = "--all" ]; then FILES="$(git ls-files)"; else FILES="$(git diff --cached --name-only --diff-filter=ACMR)"; fi
BAD=0
NAME_RE='\.(jks|keystore|p12|pfx|pem|key|keys|ppk)$|(^|/)keystore\.properties$|(^|/)(id_rsa|id_ed25519)$|PASSWORD(\.txt)?$|(^|/)\.env$'
CONTENT_RE='-----BEGIN ((RSA|EC|OPENSSH|DSA|ENCRYPTED) )?PRIVATE KEY-----|storePassword[[:space:]]*=[[:space:]]*[^[:space:]$]|keyPassword[[:space:]]*=[[:space:]]*[^[:space:]$]|KEYSTORE_PASSWORD[[:space:]]*[:=][[:space:]]*[A-Za-z0-9+/_-]{6,}'
while IFS= read -r f; do
  [ -z "$f" ] && continue
  [ -f "$f" ] || continue
  if echo "$f" | grep -Eiq "$NAME_RE"; then
    echo "BLOCKED (file name looks like a key/secret): $f"; BAD=1; continue
  fi
  # Skip binaries and this script itself / docs that merely mention the patterns.
  case "$f" in tools/check-secrets.sh|docs/*|*.md) continue;; esac
  if grep -Iq . "$f" 2>/dev/null && grep -EIn -e "$CONTENT_RE" "$f" >/dev/null 2>&1; then
    echo "BLOCKED (content looks like a credential): $f"; grep -EIn -e "$CONTENT_RE" "$f" | sed 's/=.*/=<redacted>/' | head -3; BAD=1
  fi
done <<< "$FILES"
if [ "$BAD" -ne 0 ]; then
  echo
  echo "Commit refused. Keys and passwords must never go to GitHub (use local files outside the repo and GitHub Secrets)."
  exit 1
fi
exit 0
