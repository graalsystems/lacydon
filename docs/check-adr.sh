#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# L'index des ADR dit-il la vérité, et chaque numéro n'est-il pris qu'une fois ?
#
#   docs/check-adr.sh
#
# ┌─ POURQUOI CE CONTRÔLE EXISTE ──────────────────────────────────────────────────────────────┐
# │ Deux agents travaillant en parallèle ont écrit un `0009` chacun, deux fois. `git merge` n'y │
# │ voit AUCUN conflit : les deux fiches ont des noms de fichier différents. Rien ne l'attrape  │
# │ — ni le build, ni les gates, ni la relecture, qui regarde le contenu et pas la numérotation.│
# │ Et le 2026-09-26, la fiche 0015 existait depuis la veille sans figurer à l'index : une      │
# │ décision structurante invisible de la seule page qui prétend les lister.                    │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
ADR=docs/adr
INDEX="$ADR/README.md"
rc=0
fail() { printf '  ✗ %s\n' "$*" >&2; rc=1; }

fiches=$(find "$ADR" -maxdepth 1 -name '[0-9][0-9][0-9][0-9]-*.md' | sort)
[ -n "$fiches" ] || { echo "aucune fiche dans $ADR" >&2; exit 1; }

# 1. un numéro, une fiche
doublons=$(printf '%s\n' "$fiches" | sed 's|.*/\([0-9]\{4\}\)-.*|\1|' | sort | uniq -d)
[ -z "$doublons" ] || fail "numéro(s) attribué(s) deux fois : $(echo $doublons) — renuméroter la plus récente et corriger ses liens"

# 2. chaque fiche est à l'index, et chaque ligne de l'index désigne une fiche
while IFS= read -r f; do
  n=$(basename "$f"); num=${n%%-*}
  grep -q "($n)" "$INDEX" || fail "$n : absente de l'index ($INDEX)"
done <<< "$fiches"
while IFS= read -r cite; do
  [ -f "$ADR/$cite" ] || fail "l'index cite $cite, qui n'existe pas"
done < <(grep -oE '\(([0-9]{4}-[a-z0-9-]+\.md)\)' "$INDEX" | tr -d '()' | sort -u)

# 3. l'index est-il dans l'ordre ? (une fiche rangée hors séquence se relit mal)
ordre=$(grep -oE '\(([0-9]{4})-[a-z0-9-]+\.md\)' "$INDEX" | sed 's|(\([0-9]\{4\}\).*|\1|')
[ "$ordre" = "$(printf '%s\n' "$ordre" | sort)" ] || fail "l'index n'est pas dans l'ordre des numéros"

n=$(printf '%s\n' "$fiches" | wc -l)
if [ "$rc" -eq 0 ]; then
  libre=$(printf '%04d' $(( 10#$(printf '%s\n' "$fiches" | sed 's|.*/\([0-9]\{4\}\)-.*|\1|' | sort | tail -1) + 1 )))
  printf '✅ %s fiches, index complet et ordonné, aucun numéro en double. Prochain numéro libre : %s\n' "$n" "$libre"
fi
exit "$rc"
