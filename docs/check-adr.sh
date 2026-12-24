#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Does the ADR index tell the truth, and is each number taken only once?
#
#   docs/check-adr.sh
#
# ┌─ WHY THIS CHECK EXISTS ──────────────────────────────────────────────────────────────────────┐
# │ Two agents working in parallel each wrote a `0009`, twice. `git merge` sees NO conflict      │
# │ there: the two records have different file names. Nothing catches it                         │
# │ — neither the build, nor the gates, nor review, which looks at content and not numbering.    │
# │ And on 2026-09-26, record 0015 had existed since the day before without appearing in the     │
# │ index: a structuring decision invisible from the only page that claims to list them.         │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
ADR=docs/adr
INDEX="$ADR/README.md"
rc=0
fail() { printf '  ✗ %s\n' "$*" >&2; rc=1; }

records=$(find "$ADR" -maxdepth 1 -name '[0-9][0-9][0-9][0-9]-*.md' | sort)
[ -n "$records" ] || { echo "no record in $ADR" >&2; exit 1; }

# 1. one number, one record
duplicates=$(printf '%s\n' "$records" | sed 's|.*/\([0-9]\{4\}\)-.*|\1|' | sort | uniq -d)
[ -z "$duplicates" ] || fail "number(s) assigned twice: $(echo $duplicates) — renumber the most recent one and fix its links"

# 2. each record is in the index, and each line of the index designates a record
while IFS= read -r f; do
  n=$(basename "$f"); num=${n%%-*}
  grep -q "($n)" "$INDEX" || fail "$n: missing from the index ($INDEX)"
done <<< "$records"
while IFS= read -r cite; do
  [ -f "$ADR/$cite" ] || fail "the index cites $cite, which does not exist"
done < <(grep -oE '\(([0-9]{4}-[a-z0-9-]+\.md)\)' "$INDEX" | tr -d '()' | sort -u)

# 3. is the index in order? (a record filed out of sequence is hard to read back)
order=$(grep -oE '\(([0-9]{4})-[a-z0-9-]+\.md\)' "$INDEX" | sed 's|(\([0-9]\{4\}\).*|\1|')
[ "$order" = "$(printf '%s\n' "$order" | sort)" ] || fail "the index is not in number order"

n=$(printf '%s\n' "$records" | wc -l)
if [ "$rc" -eq 0 ]; then
  free=$(printf '%04d' $(( 10#$(printf '%s\n' "$records" | sed 's|.*/\([0-9]\{4\}\)-.*|\1|' | sort | tail -1) + 1 )))
  printf '✅ %s records, index complete and ordered, no duplicate number. Next free number: %s\n' "$n" "$free"
fi
exit "$rc"
