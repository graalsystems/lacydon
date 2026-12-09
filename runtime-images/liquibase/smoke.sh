#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/liquibase, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user) et readOnlyRootFilesystem (--read-only, /tmp et /workspace en
# tmpfs comme les emptyDir du pod), réseau coupé (--network none : ni statistiques d'usage, ni
# téléchargement ; l'egress de graal-run est fermé).
#   1. identité, tini en PID 1, curl, git, jq ;
#   2. liquibase --version ;
#   3. la commande de la fiche §3.15 : --defaults-file=/opt/graal/run/liquibase.properties update,
#      mot de passe par LIQUIBASE_COMMAND_PASSWORD, contre une base H2 EN MÉMOIRE (pilote H2 hors
#      image, passé par --classpath, sha256 vérifié) ; puis la même chose contre une base H2 fichier,
#      suivie de `history` pour voir le changeset appliqué ;
#   4. pilotes PostgreSQL et MariaDB présents : la connexion échoue au réseau, pas au chargement.
# Usage : runtime-images/liquibase/smoke.sh [image]   (défaut graal-rt-test/liquibase:4.33.0)
set -euo pipefail

IMAGE=${1:-graal-rt-test/liquibase:4.33.0}
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "ÉCHEC : $*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1

step "git et jq (le script database-migration.run.sh clone le dépôt et lit le jeton)"
docker run "${RESTRICT[@]}" "$IMAGE" git --version || fail "git absent"
[ "$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'printf %s "{\"access_token\":\"t\"}" | jq -r -c .access_token')" = t ] \
    || fail "jq absent ou cassé"
echo "jq OK"

step "liquibase --version (réseau coupé, rootfs en lecture seule)"
out=$(docker run "${RESTRICT[@]}" --network none --hostname localhost --read-only --tmpfs /tmp:exec "$IMAGE" liquibase --version 2>&1)
grep -E '^Liquibase Version: 4\.33\.0$' <<<"$out" || fail "version"
grep -E 'Java Home|Starting Liquibase' <<<"$out"

step "update (§3.15) contre H2 en mémoire, puis H2 fichier + history"
mkdir -p "$work/files" "$work/run" "$work/lib"
curl -fsSL -o "$work/lib/h2.jar" https://repo1.maven.org/maven2/com/h2database/h2/2.5.252/h2-2.5.252.jar
echo "90b11dc413da82070ef15fc943282c1408e6ffd34fa68998335fea8603b5ff20  $work/lib/h2.jar" | sha256sum -c --quiet -
cat > "$work/files/changelog.yaml" <<'EOF'
databaseChangeLog:
  - changeSet:
      id: 1
      author: graal-smoke
      changes:
        - createTable:
            tableName: words
            columns:
              - column: {name: id, type: int, constraints: {primaryKey: true}}
              - column: {name: word, type: varchar(20)}
  - changeSet:
      id: 2
      author: graal-smoke
      changes:
        - insert:
            tableName: words
            columns:
              - column: {name: id, valueNumeric: 1}
              - column: {name: word, value: graal}
EOF
cat > "$work/run/liquibase.properties" <<'EOF'
changelog-file: changelog.yaml
search-path: /workspace/files
url: jdbc:h2:mem:smoke
username: sa
classpath: /opt/graal/lib/h2.jar
EOF
chmod -R a+rX "$work"
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec --tmpfs /workspace:uid=10001,gid=10001
     -v "$work/files:/workspace/files:ro" -v "$work/run:/opt/graal/run:ro" -v "$work/lib:/opt/graal/lib:ro"
     -e LIQUIBASE_COMMAND_PASSWORD=example-secret)
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" \
      liquibase --defaults-file=/opt/graal/run/liquibase.properties update 2>&1) \
    || { echo "$out"; fail "update H2 mémoire (code non nul)"; }
grep -E 'Run: +2' <<<"$out" || { echo "$out"; fail "update H2 mémoire"; }
grep 'Update has been successful' <<<"$out"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
      liquibase --defaults-file=/opt/graal/run/liquibase.properties --url=jdbc:h2:/workspace/db update >/tmp/u.log 2>&1 \
        || { cat /tmp/u.log; exit 1; }
      liquibase --defaults-file=/opt/graal/run/liquibase.properties --url=jdbc:h2:/workspace/db history 2>&1' 2>&1) \
    || { echo "$out"; fail "update + history H2 fichier (code non nul)"; }
grep -E 'changelog.yaml' <<<"$out" | head -3
[ "$(grep -c 'graal-smoke' <<<"$out")" -ge 2 ] || { echo "$out"; fail "history"; }

step "pilotes PostgreSQL et MariaDB chargés (échec attendu à la connexion, réseau coupé)"
for url in jdbc:postgresql://127.0.0.1:9/db jdbc:mariadb://127.0.0.1:9/db; do
    out=$(docker run "${RESTRICT[@]}" --network none --hostname localhost --read-only --tmpfs /tmp:exec "$IMAGE" \
          liquibase --url="$url" --username=u --password=p status --changelog-file=x.yaml 2>&1 || true)
    grep -q -i 'driver' <<<"$out" && grep -q -i -E 'cannot find|no suitable|not found' <<<"$out" \
        && { echo "$out"; fail "pilote absent pour $url"; }
    grep -m1 -i -E 'refused|Connection|Socket' <<<"$out" | cut -c1-160 || { echo "$out"; fail "$url"; }
done

printf '\nSMOKE OK : %s\n' "$IMAGE"
