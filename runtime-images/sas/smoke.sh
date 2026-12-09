#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — sas (graal-sas), sous contrainte PSA restricted simulée.
#
#   runtime-images/sas/smoke.sh [image]      (défaut : graal-rt-test/sas:1.0.0)
#
# Jamais de --user (identité PAR DÉFAUT = 10001), --cap-drop=ALL, no-new-privileges, rootfs en lecture
# seule avec des tmpfs sur HOME, /tmp et /workspace, réseau coupé. Vérifie : identité, tini en PID 1,
# curl, la version, un programme réel (DATA step, PROC SORT/MEANS/SQL, LIBNAME vers /workspace en
# Parquet) et la PROPAGATION des codes de sortie 0, 2 (ERROR) et 3 (construction hors liste), dont
# dépendent l'état du Job et la podFailurePolicy.
set -euo pipefail

IMAGE="${1:-graal-rt-test/sas:1.0.0}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges --network none)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777
    --tmpfs /workspace:rw,exec,nosuid,mode=1777)
fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }

expect "uid" "10001" "$(docker run --rm "${PSA[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'set -e; curl --version | head -1' >/dev/null && pass "curl" || ko "curl"
expect "version" "graal-sas 1.0.0" "$(docker run --rm "${PSA[@]}" "$IMAGE" graal-sas version)"

prog='libname perm "/workspace/out/entrepot";
data perm.v; input r $ m @@; datalines;
n 1 s 2 n 3 e 4
;
run;
proc sort data=perm.v out=s; by r; run;
proc means data=s noprint; class r; var m; output out=t sum=total; run;
proc sql noprint; select sum(total) into :tot trimmed from t where _type_ = 1; quit;
%put SMOKE_TOTAL=&tot;'
out=$(docker run --rm "${PSA[@]}" "${RO[@]}" -e PROG="$prog" "$IMAGE" sh -c \
  'printf "%s\n" "$PROG" > /workspace/p.sas && graal-sas run /workspace/p.sas --out /workspace/out; echo "RC=$?"; ls /workspace/out/entrepot')
echo "$out" | grep -q '^SMOKE_TOTAL=10$' && pass "programme : total = 10" || { ko "programme"; echo "$out" | tail -20; }
echo "$out" | grep -q '^RC=0$' && pass "code 0" || ko "code 0"
echo "$out" | grep -q '^v.parquet$' && pass "LIBNAME vers /workspace : v.parquet écrit" || ko "parquet"
echo "$out" | grep -q '^GRAAL_RUN_RESULTS {' && pass "ligne GRAAL_RUN_RESULTS" || ko "GRAAL_RUN_RESULTS"

rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'printf "data a; set absente; run;\n" > /workspace/e.sas && exec graal-sas run /workspace/e.sas --out /workspace/out' >/dev/null || rc=$?
expect "code d'une ERROR" "2" "$rc"
rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'printf "proc reg data=a; run;\n" > /workspace/u.sas && exec graal-sas run /workspace/u.sas --out /workspace/out' >/dev/null || rc=$?
expect "code d'une construction hors liste" "3" "$rc"

if [ "$fail" = 0 ]; then echo "SMOKE sas OK"; else echo "SMOKE sas ÉCHEC"; exit 1; fi
