#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — sas (graal-sas), under a simulated PSA restricted constraint.
#
#   runtime-images/sas/smoke.sh [image]      (default: graal-rt-test/sas:1.0.0)
#
# Never --user (DEFAULT identity = 10001), --cap-drop=ALL, no-new-privileges, read-only
# rootfs with tmpfs on HOME, /tmp and /workspace, network cut off. Verifies: identity, tini as PID 1,
# curl, the version, a real program (DATA step, PROC SORT/MEANS/SQL, LIBNAME to /workspace as
# Parquet) and the PROPAGATION of exit codes 0, 2 (ERROR) and 3 (construct outside the list), on which
# the Job state and the podFailurePolicy depend.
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }

expect "uid" "10001" "$(docker run --rm "${PSA[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'set -e; curl --version | head -1' >/dev/null && pass "curl" || ko "curl"
expect "version" "graal-sas 1.0.0" "$(docker run --rm "${PSA[@]}" "$IMAGE" graal-sas version)"

prog='libname perm "/workspace/out/warehouse";
data perm.v; input r $ m @@; datalines;
n 1 s 2 n 3 e 4
;
run;
proc sort data=perm.v out=s; by r; run;
proc means data=s noprint; class r; var m; output out=t sum=total; run;
proc sql noprint; select sum(total) into :tot trimmed from t where _type_ = 1; quit;
%put SMOKE_TOTAL=&tot;'
out=$(docker run --rm "${PSA[@]}" "${RO[@]}" -e PROG="$prog" "$IMAGE" sh -c \
  'printf "%s\n" "$PROG" > /workspace/p.sas && graal-sas run /workspace/p.sas --out /workspace/out; echo "RC=$?"; ls /workspace/out/warehouse')
echo "$out" | grep -q '^SMOKE_TOTAL=10$' && pass "program: total = 10" || { ko "program"; echo "$out" | tail -20; }
echo "$out" | grep -q '^RC=0$' && pass "code 0" || ko "code 0"
echo "$out" | grep -q '^v.parquet$' && pass "LIBNAME to /workspace: v.parquet written" || ko "parquet"
echo "$out" | grep -q '^GRAAL_RUN_RESULTS {' && pass "GRAAL_RUN_RESULTS line" || ko "GRAAL_RUN_RESULTS"

rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'printf "data a; set absent; run;\n" > /workspace/e.sas && exec graal-sas run /workspace/e.sas --out /workspace/out' >/dev/null || rc=$?
expect "code of an ERROR" "2" "$rc"
rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'printf "proc reg data=a; run;\n" > /workspace/u.sas && exec graal-sas run /workspace/u.sas --out /workspace/out' >/dev/null || rc=$?
expect "code of a construct outside the list" "3" "$rc"

if [ "$fail" = 0 ]; then echo "SMOKE sas OK"; else echo "SMOKE sas FAILED"; exit 1; fi
