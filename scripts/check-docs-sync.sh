#!/usr/bin/env bash
# Keeps the owner-facing docs in step with the code (finish-plan item F-02).
#
# 1. Every "OWNER-INPUT: L-xx" tag in *.kt and *.tsx needs a row in docs/owner-inputs.md that names the same file path
#    and the same story id.
# 2. Every docs/stories/L-*.md needs a row in the story table of docs/status.md.
#
# Usage: scripts/check-docs-sync.sh        (run from anywhere inside the repo)
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

fail=0

while IFS=: read -r file line rest; do
  id="$(printf '%s' "$rest" | grep -o 'OWNER-INPUT: L-[0-9]*' | head -1 | sed 's/OWNER-INPUT: //')"
  [ -n "$id" ] || continue
  if ! grep -F "$file" docs/owner-inputs.md | grep -qF "$id"; then
    echo "::error::$file:$line has 'OWNER-INPUT: $id' but docs/owner-inputs.md has no row naming $id and this file"
    fail=1
  fi
done < <(git grep -n 'OWNER-INPUT: L-' -- '*.kt' '*.tsx' || true)

for story in docs/stories/L-*.md; do
  id="$(basename "$story" | grep -o '^L-[0-9]*')"
  if ! grep -q "^| $id |" docs/status.md; then
    echo "::error::$story has no row '| $id |' in the story table of docs/status.md"
    fail=1
  fi
done

if [ "$fail" -ne 0 ]; then
  echo "Docs are out of sync. See docs/finish-plan.md (F-01, F-02)."
  exit 1
fi
echo "Docs in sync: every OWNER-INPUT tag is in owner-inputs.md and every story has a status row."
