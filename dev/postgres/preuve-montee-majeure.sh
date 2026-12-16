#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preuve, avec Docker seul, de la montée de majeure d'une base PostgreSQL gérée (ADR 0100, addendum du 2026-12-16).
#
#   dev/postgres/preuve-montee-majeure.sh [ANCIENNE_MAJEURE [NOUVELLE_MAJEURE]]      (17 puis 18 par défaut)
#
# Rejoue les TROIS scripts du Job de copie, extraits tels quels de ManagedPostgresUpgrade.java (precheck, serveur de l'ancienne
# majeure, copie), dans les conditions du Job : utilisateur 999, racine en lecture seule, aucune capacité, volumes pour les
# données, le socket et /tmp. Le sidecar natif de Kubernetes y est remplacé par un second conteneur. Puis vérifie que la
# nouvelle majeure démarre sur pgdata<N> comme le StatefulSet basculé, que les mots de passe des comptes sont ceux d'avant et
# que l'ancien répertoire démarre toujours sous l'ancienne image (retour arrière).
set -Eeuo pipefail
cd "$(dirname "$0")/../.."
FROM=${1:-17}; TARGET=${2:-18}
SRC=backend/app/src/main/java/graal/systems/system/scheduler/k8s/ManagedPostgresUpgrade.java
P=graal-pgup-$$
W=$(mktemp -d)
ADMIN_PW=$(openssl rand -hex 12); RO_PW=$(openssl rand -hex 12)
IMG_OLD=postgres:$FROM; IMG_NEW=postgres:$TARGET
cleanup() { docker rm -f $P-seed $P-old $P-new $P-old2 >/dev/null 2>&1 || true; docker volume rm -f $P-data $P-sock $P-tmp >/dev/null 2>&1 || true; rm -rf "$W"; }
trap cleanup EXIT

python3 -I - "$SRC" "$W" <<'PY'
import re, sys
src = open(sys.argv[1]).read()
for name in ("PRECHECK", "OLD_SERVER", "COPY"):
    body = re.search(r'static final String ' + name + r' = """\n(.*?)"""', src, re.S).group(1)
    ind = len(re.search(r'static final String ' + name + r' = """\n.*?\n( *)"""', src, re.S).group(1))
    lines = [(l[ind:] if l.strip() else "") for l in body.split("\n")[:-1]]
    open(f"{sys.argv[2]}/{name.lower()}.sh", "w").write("\n".join(lines).replace("\\\\", "\\") + "\n")
PY

for v in data sock tmp; do docker volume create $P-$v >/dev/null; docker run --rm -u 0 -v $P-$v:/d "$IMG_OLD" chown 999:999 /d; done
echo "== base d'origine ($IMG_OLD)"
docker run -d --name $P-seed -u 999 -v $P-data:/var/lib/postgresql/data -e PGDATA=/var/lib/postgresql/data/pgdata \
  -e POSTGRES_PASSWORD="$ADMIN_PW" -e POSTGRES_DB=graal "$IMG_OLD" >/dev/null
until docker exec $P-seed pg_isready -q -h 127.0.0.1 2>/dev/null; do sleep 1; done; sleep 3
docker exec -i -e PGPASSWORD="$ADMIN_PW" -e RO="$RO_PW" $P-seed bash -c 'psql -h 127.0.0.1 -U postgres -v ON_ERROR_STOP=1 -v ro="$RO" -d graal' >/dev/null <<'SQL'
create role graal_ro login password :'ro';
create schema sales;
create table sales.orders(id bigserial primary key, label text, amount numeric(12,2), at timestamptz default now());
insert into sales.orders(label, amount) select 'o' || g, g * 1.5 from generate_series(1, 20000) g;
create index on sales.orders(label);
create materialized view sales.m as select count(*) n from sales.orders;
create extension pgcrypto;
grant usage on schema sales to graal_ro; grant select on all tables in schema sales to graal_ro;
create database second;
SQL
docker exec -e PGPASSWORD="$ADMIN_PW" $P-seed psql -h 127.0.0.1 -U postgres -d second -c "create table t(a int); insert into t values (1),(2),(3);" >/dev/null
docker stop -t 60 $P-seed >/dev/null

echo "== copie $FROM -> $TARGET (les scripts du Job)"
ENVS=(-e FROM=$FROM -e TARGET=$TARGET -e ADMIN=postgres -e OLD=/var/lib/postgresql/data/pgdata -e NEW=/var/lib/postgresql/data/pgdata$TARGET
      -e DATA=/var/lib/postgresql/data -e SOCK=/sock -e "INITDB_ARGS=--auth-local=scram-sha-256 --auth-host=scram-sha-256")
COMMON=(-u 999 --read-only --cap-drop ALL --security-opt no-new-privileges "${ENVS[@]}"
        -v $P-data:/var/lib/postgresql/data -v $P-sock:/sock -v $P-tmp:/tmp)
docker run --rm "${COMMON[@]}" "$IMG_NEW" /bin/bash -c "$(cat "$W/precheck.sh")"
docker run -d --name $P-old "${COMMON[@]}" "$IMG_OLD" /bin/bash -c "$(cat "$W/old_server.sh")" >/dev/null
until docker exec $P-old /bin/bash -c 'pg_isready -q -h "$SOCK/old"'; do sleep 2; done
docker run --rm "${COMMON[@]}" "$IMG_NEW" /bin/bash -c "$(cat "$W/copy.sh")"
docker stop -t 60 $P-old >/dev/null

echo "== la nouvelle majeure démarre sur pgdata$TARGET, comme le StatefulSet basculé"
docker run -d --name $P-new -u 999 -v $P-data:/var/lib/postgresql/data -e PGDATA=/var/lib/postgresql/data/pgdata$TARGET \
  -e POSTGRES_PASSWORD="$ADMIN_PW" "$IMG_NEW" >/dev/null
until docker exec $P-new pg_isready -q -h 127.0.0.1 2>/dev/null; do sleep 1; done
q() { docker exec -e PGPASSWORD="$1" $P-new psql -h 127.0.0.1 -U "$2" -d "$3" -At -c "$4"; }
[ "$(q "$ADMIN_PW" postgres graal 'select count(*) from sales.orders')" = 20000 ] || { echo "ÉCHEC : lignes"; exit 1; }
[ "$(q "$ADMIN_PW" postgres graal 'select n from sales.m')" = 20000 ] || { echo "ÉCHEC : vue matérialisée"; exit 1; }
[ "$(q "$ADMIN_PW" postgres graal "select count(*) from pg_extension where extname='pgcrypto'")" = 1 ] || { echo "ÉCHEC : extension"; exit 1; }
[ "$(q "$RO_PW" graal_ro graal 'select count(*) from sales.orders')" = 20000 ] || { echo "ÉCHEC : le compte en lecture seule n'ouvre plus avec son mot de passe"; exit 1; }
[ "$(q "$ADMIN_PW" postgres second 'select count(*) from t')" = 3 ] || { echo "ÉCHEC : seconde base"; exit 1; }
q "$ADMIN_PW" postgres graal 'select substr(version(), 1, 16)'
docker stop $P-new >/dev/null

echo "== retour arrière : l'ancien répertoire démarre toujours sous $IMG_OLD"
docker run -d --name $P-old2 -u 999 -v $P-data:/var/lib/postgresql/data -e PGDATA=/var/lib/postgresql/data/pgdata \
  -e POSTGRES_PASSWORD="$ADMIN_PW" "$IMG_OLD" >/dev/null
until docker exec $P-old2 pg_isready -q -h 127.0.0.1 2>/dev/null; do sleep 1; done
[ "$(docker exec -e PGPASSWORD="$ADMIN_PW" $P-old2 psql -h 127.0.0.1 -U postgres -d graal -At -c 'select count(*) from sales.orders')" = 20000 ] \
  || { echo "ÉCHEC : l'ancien répertoire"; exit 1; }
echo "OK : montée $FROM -> $TARGET prouvée (données, comptes, ancien répertoire intact)"
