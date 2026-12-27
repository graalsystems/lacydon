#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh: the managed KDC, under a simulated PSA restricted constraint (--read-only, --cap-drop=ALL,
# no-new-privileges, default identity 10001, database in a tmpfs = the pod's in-memory emptyDir).
#
#   runtime-images/kdc/smoke.sh [image]      (default: graal-rt-test/kdc:1.21.3)
#
# Proves: startup, kinit with derived password, service ticket at the right kvno, keytab built from the
# derived password (what graal-api does) accepted, wrong password refused, database IDENTICAL after
# restart (an earlier TGT still works), two isolated realms (same principal name, different keys),
# reserved principal refused at startup; PKINIT (lot KG2a, GRAAL_KDC_PKINIT=1): startup, derived material
# without the authority key, "sso" principal without a key, run principal still opened by its password,
# refusal of an "sso" principal without PKINIT and of an unknown third field. The kinit -X by certificate
# is proven by KdcPkinitTest (certificates signed by graal-api). Trusts (lot KG3, GRAAL_KDC_TRUSTS): an MIT
# PARTNER (the KDC "b", which plays the role of the AD: krbtgt/TRUST@BETA set by kadmin.local to the
# DERIVED trust password): a principal of the partner gets a ticket of a service of the managed realm, in
# AES; rotation without interruption (keys n-1 and n), older key refused; no outgoing krbtgt; refusal at
# startup: "out", "both", partner = realm, wrong previous one, 6 trusts. The trust with a real AD (Samba):
# dev/smoke/kerberos-k0.sh --steps trust.
# Host dependencies: docker, openssl.
set -euo pipefail
IMAGE="${1:-graal-rt-test/kdc:1.21.3}"
W="$(mktemp -d)"; NET="graal-kdc-smoke-$$"
PSA=(--read-only --cap-drop=ALL --security-opt=no-new-privileges)
cleanup() {
  docker rm -f "$NET-a" "$NET-b" "$NET-bad" "$NET-p" "$NET-m" "$NET-badm" "$NET-bad2" "$NET-bad3" "$NET-t" "$NET-bad4" "$NET-bad5" "$NET-bad6" "$NET-bad7" "$NET-bad8" \
    "$NET-bad9" "$NET-bad10" \
    >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true; rm -rf "$W"
}
trap cleanup EXIT
docker network create "$NET" >/dev/null
openssl rand -hex 32 > "$W/root-a"; openssl rand -hex 32 > "$W/root-b"; chmod 644 "$W"/root-*
mkdir -m 777 "$W/cc"
sec() { printf 'graal-kdc/v1|%s' "$2" | openssl dgst -sha256 -mac HMAC -macopt "hexkey:$(cat "$W/root-$1")" -r | cut -d' ' -f1; }
kdc() { # $1 = a|b|p|t, $2 = realm, $3 = principals, $4 = GRAAL_KDC_PKINIT, $5 = GRAAL_KDC_TRUSTS (optional);
        # the root key of p and t is that of a
  local root="$1"; [[ "$root" == [pt] ]] && root=a
  docker run -d --name "$NET-$1" --network "$NET" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 \
    -v "$W/root-$root:/etc/graal-kdc/root:ro" -e GRAAL_KDC_REALM="$2" -e GRAAL_KDC_PRINCIPALS="$3" -e GRAAL_KDC_PKINIT="${4:-}" \
    -e GRAAL_KDC_TRUSTS="${5:-}" "$IMAGE" >/dev/null
  for _ in $(seq 30); do docker logs "$NET-$1" 2>&1 | grep 'commencing operation' >/dev/null && return 0; sleep 0.5; done
  docker logs "$NET-$1" >&2; echo "FAILED: KDC $1 does not start" >&2; exit 1
}
client() { # $1 = a|b, $2 = realm, $3 = script
  printf '[libdefaults]\n  default_realm = %s\n  udp_preference_limit = 1\n[realms]\n  %s = {\n    kdc = %s:8888\n  }\n' "$2" "$2" "$NET-$1" > "$W/cc/krb5.conf"
  docker run --rm --network "$NET" "${PSA[@]}" --tmpfs /tmp -e KRB5_CONFIG=/cc/krb5.conf -e KRB5CCNAME=FILE:/cc/cache \
    -v "$W/cc:/cc" --entrypoint bash "$IMAGE" -c "$3"
}
ok() { echo "✔ $1"; }

kdc a ACME.GRAAL.TEST "run/p1:1 hive/hms.acme.svc:3"
[ "$(docker exec "$NET-a" id -u)" = 10001 ] && ok "identity 10001, read-only rootfs"
client a ACME.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@ACME.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "kinit with derived password"
client a ACME.GRAAL.TEST "kvno hive/hms.acme.svc | grep -q 'kvno = 3'" && ok "service ticket at kvno 3"
client a ACME.GRAAL.TEST "printf 'addent -password -p hive/hms.acme.svc@ACME.GRAAL.TEST -k 3 -e aes256-cts-hmac-sha1-96\n%s\nwkt /tmp/k\n' '$(sec a 'principal|hive/hms.acme.svc@ACME.GRAAL.TEST|3')' | ktutil >/dev/null 2>&1; kvno -k /tmp/k hive/hms.acme.svc | grep -q 'keytab entry valid'" \
  && ok "keytab built from the derived password, accepted"
if client a ACME.GRAAL.TEST "printf 'faux\n' | kinit run/p1 >/dev/null 2>&1"; then echo "FAILED: wrong password accepted" >&2; exit 1; fi
ok "wrong password refused"
docker restart "$NET-a" >/dev/null
for _ in $(seq 30); do [ "$(docker logs "$NET-a" 2>&1 | grep -c 'commencing operation')" -ge 2 ] && break; sleep 0.5; done
client a ACME.GRAAL.TEST "kvno hive/hms.acme.svc >/dev/null" && ok "after restart, the earlier TGT still works (identical database)"
rm -f "$W/cc/cache"
kdc b BETA.GRAAL.TEST "run/p1:1"
if client b BETA.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@ACME.GRAAL.TEST|1')' | kinit run/p1 >/dev/null 2>&1"; then
  echo "FAILED: the password of realm A opens realm B" >&2; exit 1; fi
client b BETA.GRAAL.TEST "printf '%s\n' '$(sec b 'principal|run/p1@BETA.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "two isolated realms: same name, different keys"
docker run -d --name "$NET-bad" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
  -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="krbtgt/X:1" "$IMAGE" >/dev/null
sleep 2
[ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-bad")" = 2 ] && docker logs "$NET-bad" 2>&1 | grep 'principal refused' >/dev/null && ok "reserved principal refused at startup"

# --- PKINIT (lot KG2a) ---
kdc p PKI.GRAAL.TEST "run/p1:1 alice:1:sso" 1
docker logs "$NET-p" 2>&1 | grep 'PKINIT active' >/dev/null && ok "PKINIT: startup (GRAAL_KDC_PKINIT=1)"
[ "$(docker exec "$NET-p" ls /var/lib/graal-kdc/pkinit | tr '\n' ' ')" = "ca.crt kdc.crt kdc.key " ] && ok "PKINIT: anchor, KDC certificate and key; the authority key is erased"
docker exec "$NET-p" openssl x509 -in /var/lib/graal-kdc/pkinit/kdc.crt -noout -ext extendedKeyUsage | grep 'Signing KDC Response' >/dev/null \
  && docker exec "$NET-p" openssl verify -CAfile /var/lib/graal-kdc/pkinit/ca.crt /var/lib/graal-kdc/pkinit/kdc.crt >/dev/null \
  && ok "PKINIT: KDC certificate (id-pkinit-KPKdc) signed by the derived authority"
docker exec -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$NET-p" kadmin.local -q 'getprinc alice' 2>/dev/null \
  | grep -q 'Number of keys: 0' && ok "PKINIT: sso principal without a key"
client p PKI.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@PKI.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "PKINIT active: the run still opens with its derived password"
if client p PKI.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|alice@PKI.GRAAL.TEST|1')' | kinit alice >/dev/null 2>&1"; then
  echo "FAILED: a derived password opens an sso principal" >&2; exit 1; fi
ok "PKINIT: no password opens an sso principal"
refused() { # $1 = container suffix, $2 = principals, $3 = PKINIT, $4 = expected pattern, $5 = GRAAL_KDC_TRUSTS
  docker run -d --name "$NET-$1" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
    -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="$2" -e GRAAL_KDC_PKINIT="$3" -e GRAAL_KDC_TRUSTS="${5:-}" "$IMAGE" >/dev/null
  for _ in $(seq 20); do [ "$(docker inspect -f '{{.State.Running}}' "$NET-$1")" = false ] && break; sleep 0.5; done
  [ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-$1")" = 2 ] && docker logs "$NET-$1" 2>&1 | grep "$4" >/dev/null
}
fail() { echo "FAILED: $1" >&2; exit 1; }
refused bad2 "alice:1:sso" "" 'sso principal without PKINIT' && ok "sso principal refused without PKINIT"
refused bad3 "alice:1:admin" 1 'principal refused' && ok "unknown third field refused"
# Review of DK1 (2026-12-06): the maximum duration of user tickets (GRAAL_KDC_USER_MAXLIFE); default 8 h.
getprinc() { docker exec -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$1" kadmin.local -q "getprinc $2" 2>/dev/null; }
getprinc "$NET-p" alice | grep -q 'Maximum ticket life: 0 days 08:00:00' && ok "user: tickets of 8 h at most by default" \
  || fail "default maxlife: $(getprinc "$NET-p" alice | grep -i 'maximum ticket')"
docker run -d --name "$NET-m" --network "$NET" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
  -e GRAAL_KDC_REALM=MAX.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="run/p1:1 alice:1:sso" -e GRAAL_KDC_PKINIT=1 -e GRAAL_KDC_USER_MAXLIFE=1h "$IMAGE" >/dev/null
for _ in $(seq 30); do docker logs "$NET-m" 2>&1 | grep 'commencing operation' >/dev/null && break; sleep 0.5; done
getprinc "$NET-m" alice | grep -q 'Maximum ticket life: 0 days 01:00:00' \
  && ! getprinc "$NET-m" run/p1 | grep -q 'Maximum ticket life: 0 days 01:00:00' \
  && ok "user: GRAAL_KDC_USER_MAXLIFE=1h → tickets of 1 h at most (run and service principals unchanged)" \
  || fail "GRAAL_KDC_USER_MAXLIFE=1h : $(getprinc "$NET-m" alice | grep -i 'maximum ticket')"
for bad in 11h 4m 90s 0h abc; do
  docker rm -f "$NET-badm" >/dev/null 2>&1 || true
  docker run -d --name "$NET-badm" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
    -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="alice:1:sso" -e GRAAL_KDC_PKINIT=1 -e GRAAL_KDC_USER_MAXLIFE="$bad" "$IMAGE" >/dev/null
  for _ in $(seq 20); do [ "$(docker inspect -f '{{.State.Running}}' "$NET-badm")" = false ] && break; sleep 0.5; done
  [ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-badm")" = 2 ] && docker logs "$NET-badm" 2>&1 | grep 'GRAAL_KDC_USER_MAXLIFE' >/dev/null \
    || fail "GRAAL_KDC_USER_MAXLIFE=$bad accepted"
done
ok "user: GRAAL_KDC_USER_MAXLIFE outside 5m..10h or malformed refused at startup (11h, 4m, 90s, 0h, abc)"

# --- Trusts (lot KG3): the KDC "b" (BETA, its own root key) plays the partner (the customer's AD) ---
T=TRUST.GRAAL.TEST; B=BETA.GRAAL.TEST
kdc t "$T" "hive/hms.t.svc:1" "" "$B:in:2:1"
docker logs "$NET-t" 2>&1 | grep "1 trust(s) ($B)" >/dev/null && ok "trust: startup with $B:in:2:1"
kadmin_t() { docker exec -i -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$NET-$1" kadmin.local -r "$2" 2>&1; }
keys="$(printf 'getprinc krbtgt/%s@%s\n' "$T" "$B" | kadmin_t t "$T")"
[[ "$(grep -c '^Key: vno' <<<"$keys")" == 4 ]] && grep -q 'Key: vno 1, aes256' <<<"$keys" && grep -q 'Key: vno 2, aes256' <<<"$keys" \
  && ! grep -q -i 'arcfour\|des' <<<"$keys" || fail "keys of krbtgt/$T@$B: $(grep 'Key:' <<<"$keys" | tr '\n' ' ')"
ok "trust: krbtgt/$T@$B at kvno 1 and 2 (rotation without interruption), AES only"
printf 'getprinc krbtgt/%s@%s\n' "$B" "$T" | kadmin_t t "$T" | grep 'does not exist' >/dev/null || fail "an outgoing krbtgt exists"
ok "trust: no outgoing krbtgt (krbtgt/$B@$T absent)"
# The partner sets the trust password (kvno 1, then 2, then 3), through stdin of kadmin.local.
partner_key() { # $1 = kvno; cpw beyond the first (cpw adds 1 to the kvno)
  if [[ "$1" == 1 ]]; then
    printf 'addprinc -pw %s krbtgt/%s@%s\nmodprinc -kvno 1 krbtgt/%s@%s\n' "$(sec a "trust|$T|$B|1")" "$T" "$B" "$T" "$B" | kadmin_t b "$B" >/dev/null
  else
    printf 'cpw -pw %s krbtgt/%s@%s\n' "$(sec a "trust|$T|$B|$1")" "$T" "$B" | kadmin_t b "$B" >/dev/null
  fi
}
cross() { # the principal run/p1@BETA requests a ticket for hive/hms.t.svc@TRUST
  printf '[libdefaults]\n  default_realm = %s\n  udp_preference_limit = 1\n  dns_lookup_kdc = false\n  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96\n[realms]\n  %s = {\n    kdc = %s:8888\n  }\n  %s = {\n    kdc = %s:8888\n  }\n[capaths]\n  %s = {\n    %s = .\n  }\n' \
    "$B" "$B" "$NET-b" "$T" "$NET-t" "$B" "$T" > "$W/cc/krb5.conf"
  rm -f "$W/cc/cache"
  # The password through stdin (never in the docker arguments, readable by ps and docker inspect).
  docker run --rm -i --network "$NET" "${PSA[@]}" --tmpfs /tmp -e KRB5_CONFIG=/cc/krb5.conf -e KRB5CCNAME=FILE:/cc/cache \
    -v "$W/cc:/cc" --entrypoint bash "$IMAGE" -c "kinit run/p1 >/dev/null && kvno hive/hms.t.svc@$T 2>&1 && klist -e 2>&1" \
    <<<"$(sec b "principal|run/p1@$B|1")"
}
out="$(cross)" && fail "inter-realm ticket issued WITHOUT a key at the partner"
ok "trust: refused as long as the partner has not set the password"
partner_key 1
out="$(cross)" || fail "kvno 1 (previous): $out"
grep -q "krbtgt/$T@$B" <<<"$out" && grep -A1 "hive/hms.t.svc@$T" <<<"$out" | grep -q 'aes256-cts-hmac-sha1-96, aes256-cts-hmac-sha1-96' \
  && ok "trust: run/p1@$B gets hive/hms.t.svc@$T through krbtgt/$T@$B, AES256, at the previous kvno (1)" || fail "kvno 1: $out"
partner_key 2
out="$(cross)" && ok "trust: at the current kvno (2) too" || fail "kvno 2: $out"
partner_key 3
out="$(cross)" && fail "kvno 3 accepted while the KDC only serves 1 and 2"
ok "trust: a password that the KDC does not serve is refused (kvno 3)"
refused bad4 "" "" 'trust refused' "$B:out:1" && ok "trust: out direction refused" || fail "out direction accepted"
refused bad5 "" "" 'trust refused' "$B:both:1" && ok "trust: both direction refused" || fail "both direction accepted"
refused bad6 "" "" 'trust refused' "ACME.GRAAL.TEST:in:1" && ok "trust: partner = realm refused" || fail "partner = realm accepted"
refused bad7 "" "" 'trust refused' "$B:in:3:1" && ok "trust: previous ≠ kvno - 1 refused" || fail "wrong previous one accepted"
refused bad9 "" "" 'trust refused' "OTHER.GRAAL:in:1" && ok "trust: a graal realm (*.GRAAL) refused" || fail "*.GRAAL accepted"
refused bad10 "" "" 'trust refused' "AD..ACME:in:1" && ok "trust: empty DNS label refused" || fail "empty label accepted"
refused bad8 "" "" 'more than 5 trusts' "P1.T:in:1 P2.T:in:1 P3.T:in:1 P4.T:in:1 P5.T:in:1 P6.T:in:1" && ok "trust: 6 trusts refused" \
  || fail "6 trusts accepted"
echo "smoke kdc: green"
