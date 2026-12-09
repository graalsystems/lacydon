#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Galerie et actions low-code du BINAIRE natif (ADR 0107, « Banc complet du binaire ») : les 6 opérations du contrat
# (templates, versions, métadonnée, rendu, actions verify et code), par claire, locataire energie-demo (seed joué).
# REALM = le realm energie-demo-… (sortie du seed), PWFILE = fichier du mot de passe de démo (GRAAL_DEMO_PASSWORD).
# Sortie : une ligne par appel, code HTTP et empreinte du corps, pour comparer le binaire et la JVM.
set -uo pipefail
cd "$(dirname "$0")/../../.." && . dev/lib/common.sh
API=${API:-http://127.0.0.1:18290}
T=$(user_token "$REALM" graal-ui claire "$(cat "$PWFILE")")
[ -n "$T" ] || { echo "pas de jeton claire"; exit 2; }
DAG='{"id":"d","tasks":[{"id":"r","type":"read","params":{"type":"file","connector":{"type":"local"},"object":{"type":"parquet","path":"/tmp/x"}}}]}'
VALUES='{"bucket":"energie-demo","input_path":"raw/eco2mix/","structure":[{"name":"code_insee_region","type":"str"}],"column":"code_insee_region","value":"11","output_path":"curated/idf"}'
c() { local m=$1 p=$2 b=${3:-} out code; out=$(mktemp)
  local a=(-s -m 60 -o "$out" -w '%{http_code}' -X "$m" -H "Authorization: Bearer $T" -H 'X-Tenant: energie-demo' -H 'Accept: */*')
  [ -n "$b" ] && a+=(-H 'Content-Type: application/json' --data-raw "$b")
  code=$(curl --noproxy '*' "${a[@]}" "$API/api/v1$p")
  printf '%s %s %s → %s %s octets %s\n' "$m" "$p" "${b:0:20}" "$code" "$(wc -c < "$out")" "$(head -c 160 "$out" | tr -d '\n' | tr -c '[:print:]' '.')"; rm -f "$out"; }
c GET /templates
c GET /templates/filtrer-parquet-s3/versions
c GET /templates/filtrer-parquet-s3/versions/1.0.0
c POST /renders/filtrer-parquet-s3/versions/1.0.0 "$VALUES"
c GET /tasks/actions
c POST /tasks/actions "{\"type\":\"verify\",\"language\":\"pandas\",\"dag\":$DAG}"
c POST /tasks/actions "{\"type\":\"code\",\"language\":\"pandas\",\"dag\":$DAG}"
