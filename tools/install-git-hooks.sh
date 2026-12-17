#!/usr/bin/env bash
# One-time: make git use the hooks in tools/git-hooks (blocks committing keys and passwords).
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
git config core.hooksPath tools/git-hooks
echo "Git hooks enabled (core.hooksPath=tools/git-hooks)."
