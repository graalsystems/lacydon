#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — le KDC géré, sous contrainte PSA restricted simulée (--read-only, --cap-drop=ALL, no-new-privileges,
# identité par défaut 10001, base dans un tmpfs = l'emptyDir en mémoire du pod).
#
#   runtime-images/kdc/smoke.sh [image]      (défaut : graal-rt-test/kdc:1.21.3)
#
# Prouve : démarrage, kinit par mot de passe dérivé, ticket de service au bon kvno, keytab construite depuis le
# mot de passe dérivé (ce que fait graal-api) acceptée, mauvais mot de passe refusé, base IDENTIQUE après
# redémarrage (un TGT d'avant sert encore), deux realms isolés (même nom de principal, clés différentes),
# principal réservé refusé au démarrage ; PKINIT (lot KG2a, GRAAL_KDC_PKINIT=1) : démarrage, matière dérivée sans la
# clé de l'autorité, principal « sso » sans clé, principal de run toujours ouvert par son mot de passe, refus d'un
# principal « sso » sans PKINIT et d'un troisième champ inconnu. Le kinit -X par certificat est prouvé par
# KdcPkinitTest (certificats signés par graal-api). Confiances (lot KG3, GRAAL_KDC_TRUSTS) : un PARTENAIRE MIT (le KDC
# « b », qui joue le rôle de l'AD : krbtgt/TRUST@BETA posé par kadmin.local au mot de passe de confiance DÉRIVÉ) — un
# principal du partenaire obtient un ticket d'un service du realm géré, en AES ; rotation sans coupure (clés n-1 et n),
# clé plus ancienne refusée ; aucun krbtgt sortant ; refus au démarrage : « out », « both », partenaire = realm, précédent
# faux, 6 confiances. La confiance avec un vrai AD (Samba) : dev/smoke/kerberos-k0.sh --etapes confiance.
# Dépendances hôte : docker, openssl.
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
kdc() { # $1 = a|b|p|t, $2 = realm, $3 = principaux, $4 = GRAAL_KDC_PKINIT, $5 = GRAAL_KDC_TRUSTS (facultatifs) ;
        # la clé racine de p et de t est celle de a
  local root="$1"; [[ "$root" == [pt] ]] && root=a
  docker run -d --name "$NET-$1" --network "$NET" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 \
    -v "$W/root-$root:/etc/graal-kdc/root:ro" -e GRAAL_KDC_REALM="$2" -e GRAAL_KDC_PRINCIPALS="$3" -e GRAAL_KDC_PKINIT="${4:-}" \
    -e GRAAL_KDC_TRUSTS="${5:-}" "$IMAGE" >/dev/null
  for _ in $(seq 30); do docker logs "$NET-$1" 2>&1 | grep -q 'commencing operation' && return 0; sleep 0.5; done
  docker logs "$NET-$1" >&2; echo "ÉCHEC : le KDC $1 ne démarre pas" >&2; exit 1
}
client() { # $1 = a|b, $2 = realm, $3 = script
  printf '[libdefaults]\n  default_realm = %s\n  udp_preference_limit = 1\n[realms]\n  %s = {\n    kdc = %s:8888\n  }\n' "$2" "$2" "$NET-$1" > "$W/cc/krb5.conf"
  docker run --rm --network "$NET" "${PSA[@]}" --tmpfs /tmp -e KRB5_CONFIG=/cc/krb5.conf -e KRB5CCNAME=FILE:/cc/cache \
    -v "$W/cc:/cc" --entrypoint bash "$IMAGE" -c "$3"
}
ok() { echo "✔ $1"; }

kdc a ACME.GRAAL.TEST "run/p1:1 hive/hms.acme.svc:3"
[ "$(docker exec "$NET-a" id -u)" = 10001 ] && ok "identité 10001, rootfs en lecture seule"
client a ACME.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@ACME.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "kinit par mot de passe dérivé"
client a ACME.GRAAL.TEST "kvno hive/hms.acme.svc | grep -q 'kvno = 3'" && ok "ticket de service au kvno 3"
client a ACME.GRAAL.TEST "printf 'addent -password -p hive/hms.acme.svc@ACME.GRAAL.TEST -k 3 -e aes256-cts-hmac-sha1-96\n%s\nwkt /tmp/k\n' '$(sec a 'principal|hive/hms.acme.svc@ACME.GRAAL.TEST|3')' | ktutil >/dev/null 2>&1; kvno -k /tmp/k hive/hms.acme.svc | grep -q 'keytab entry valid'" \
  && ok "keytab construite depuis le mot de passe dérivé : acceptée"
if client a ACME.GRAAL.TEST "printf 'faux\n' | kinit run/p1 >/dev/null 2>&1"; then echo "ÉCHEC : mauvais mot de passe accepté" >&2; exit 1; fi
ok "mauvais mot de passe refusé"
docker restart "$NET-a" >/dev/null
for _ in $(seq 30); do [ "$(docker logs "$NET-a" 2>&1 | grep -c 'commencing operation')" -ge 2 ] && break; sleep 0.5; done
client a ACME.GRAAL.TEST "kvno hive/hms.acme.svc >/dev/null" && ok "après redémarrage, le TGT d'avant sert encore (base identique)"
rm -f "$W/cc/cache"
kdc b BETA.GRAAL.TEST "run/p1:1"
if client b BETA.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@ACME.GRAAL.TEST|1')' | kinit run/p1 >/dev/null 2>&1"; then
  echo "ÉCHEC : le mot de passe du realm A ouvre le realm B" >&2; exit 1; fi
client b BETA.GRAAL.TEST "printf '%s\n' '$(sec b 'principal|run/p1@BETA.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "deux realms isolés : même nom, clés différentes"
docker run -d --name "$NET-bad" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
  -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="krbtgt/X:1" "$IMAGE" >/dev/null
sleep 2
[ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-bad")" = 2 ] && docker logs "$NET-bad" 2>&1 | grep -q 'principal refusé' && ok "principal réservé refusé au démarrage"

# --- PKINIT (lot KG2a) ---
kdc p PKI.GRAAL.TEST "run/p1:1 alice:1:sso" 1
docker logs "$NET-p" 2>&1 | grep -q 'PKINIT actif' && ok "PKINIT : démarrage (GRAAL_KDC_PKINIT=1)"
[ "$(docker exec "$NET-p" ls /var/lib/graal-kdc/pkinit | tr '\n' ' ')" = "ca.crt kdc.crt kdc.key " ] && ok "PKINIT : ancre, certificat et clé du KDC ; la clé de l'autorité est effacée"
docker exec "$NET-p" openssl x509 -in /var/lib/graal-kdc/pkinit/kdc.crt -noout -ext extendedKeyUsage | grep -q 'Signing KDC Response' \
  && docker exec "$NET-p" openssl verify -CAfile /var/lib/graal-kdc/pkinit/ca.crt /var/lib/graal-kdc/pkinit/kdc.crt >/dev/null \
  && ok "PKINIT : certificat du KDC (id-pkinit-KPKdc) signé par l'autorité dérivée"
docker exec -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$NET-p" kadmin.local -q 'getprinc alice' 2>/dev/null \
  | grep -q 'Number of keys: 0' && ok "PKINIT : principal sso sans clé"
client p PKI.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|run/p1@PKI.GRAAL.TEST|1')' | kinit run/p1 >/dev/null" && ok "PKINIT actif : le run s'ouvre toujours par son mot de passe dérivé"
if client p PKI.GRAAL.TEST "printf '%s\n' '$(sec a 'principal|alice@PKI.GRAAL.TEST|1')' | kinit alice >/dev/null 2>&1"; then
  echo "ÉCHEC : un mot de passe dérivé ouvre un principal sso" >&2; exit 1; fi
ok "PKINIT : aucun mot de passe n'ouvre un principal sso"
refused() { # $1 = suffixe du conteneur, $2 = principaux, $3 = PKINIT, $4 = motif attendu, $5 = GRAAL_KDC_TRUSTS
  docker run -d --name "$NET-$1" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
    -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="$2" -e GRAAL_KDC_PKINIT="$3" -e GRAAL_KDC_TRUSTS="${5:-}" "$IMAGE" >/dev/null
  for _ in $(seq 20); do [ "$(docker inspect -f '{{.State.Running}}' "$NET-$1")" = false ] && break; sleep 0.5; done
  [ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-$1")" = 2 ] && docker logs "$NET-$1" 2>&1 | grep -q "$4"
}
fail() { echo "ÉCHEC : $1" >&2; exit 1; }
refused bad2 "alice:1:sso" "" 'principal sso sans PKINIT' && ok "principal sso refusé sans PKINIT"
refused bad3 "alice:1:admin" 1 'principal refusé' && ok "troisième champ inconnu refusé"
# Revue de DK1 (2026-12-06) : la durée maximale des tickets d'utilisateur (GRAAL_KDC_USER_MAXLIFE) ; défaut 8 h.
getprinc() { docker exec -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$1" kadmin.local -q "getprinc $2" 2>/dev/null; }
getprinc "$NET-p" alice | grep -q 'Maximum ticket life: 0 days 08:00:00' && ok "utilisateur : tickets de 8 h au plus par défaut" \
  || fail "maxlife par défaut : $(getprinc "$NET-p" alice | grep -i 'maximum ticket')"
docker run -d --name "$NET-m" --network "$NET" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
  -e GRAAL_KDC_REALM=MAX.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="run/p1:1 alice:1:sso" -e GRAAL_KDC_PKINIT=1 -e GRAAL_KDC_USER_MAXLIFE=1h "$IMAGE" >/dev/null
for _ in $(seq 30); do docker logs "$NET-m" 2>&1 | grep -q 'commencing operation' && break; sleep 0.5; done
getprinc "$NET-m" alice | grep -q 'Maximum ticket life: 0 days 01:00:00' \
  && ! getprinc "$NET-m" run/p1 | grep -q 'Maximum ticket life: 0 days 01:00:00' \
  && ok "utilisateur : GRAAL_KDC_USER_MAXLIFE=1h → tickets d'1 h au plus (les principaux de run et de service inchangés)" \
  || fail "GRAAL_KDC_USER_MAXLIFE=1h : $(getprinc "$NET-m" alice | grep -i 'maximum ticket')"
for bad in 11h 4m 90s 0h abc; do
  docker rm -f "$NET-badm" >/dev/null 2>&1 || true
  docker run -d --name "$NET-badm" "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 -v "$W/root-a:/etc/graal-kdc/root:ro" \
    -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PRINCIPALS="alice:1:sso" -e GRAAL_KDC_PKINIT=1 -e GRAAL_KDC_USER_MAXLIFE="$bad" "$IMAGE" >/dev/null
  for _ in $(seq 20); do [ "$(docker inspect -f '{{.State.Running}}' "$NET-badm")" = false ] && break; sleep 0.5; done
  [ "$(docker inspect -f '{{.State.ExitCode}}' "$NET-badm")" = 2 ] && docker logs "$NET-badm" 2>&1 | grep -q 'GRAAL_KDC_USER_MAXLIFE' \
    || fail "GRAAL_KDC_USER_MAXLIFE=$bad accepté"
done
ok "utilisateur : GRAAL_KDC_USER_MAXLIFE hors de 5m..10h ou mal formée refusée au démarrage (11h, 4m, 90s, 0h, abc)"

# --- Confiances (lot KG3) : le KDC « b » (BETA, sa propre clé racine) joue le partenaire (l'AD du client) ---
T=TRUST.GRAAL.TEST; B=BETA.GRAAL.TEST
kdc t "$T" "hive/hms.t.svc:1" "" "$B:in:2:1"
docker logs "$NET-t" 2>&1 | grep -q "1 confiance(s) ($B)" && ok "confiance : démarrage avec $B:in:2:1"
kadmin_t() { docker exec -i -e KRB5_KDC_PROFILE=/var/lib/graal-kdc/kdc.conf -e KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf "$NET-$1" kadmin.local -r "$2" 2>&1; }
keys="$(printf 'getprinc krbtgt/%s@%s\n' "$T" "$B" | kadmin_t t "$T")"
[[ "$(grep -c '^Key: vno' <<<"$keys")" == 4 ]] && grep -q 'Key: vno 1, aes256' <<<"$keys" && grep -q 'Key: vno 2, aes256' <<<"$keys" \
  && ! grep -q -i 'arcfour\|des' <<<"$keys" || fail "clés de krbtgt/$T@$B : $(grep 'Key:' <<<"$keys" | tr '\n' ' ')"
ok "confiance : krbtgt/$T@$B aux kvno 1 et 2 (rotation sans coupure), AES seul"
printf 'getprinc krbtgt/%s@%s\n' "$B" "$T" | kadmin_t t "$T" | grep -q 'does not exist' || fail "un krbtgt sortant existe"
ok "confiance : aucun krbtgt sortant (krbtgt/$B@$T absent)"
# Le partenaire pose le mot de passe de confiance (kvno 1, puis 2, puis 3), par stdin de kadmin.local.
partner_key() { # $1 = kvno ; cpw au-delà du premier (cpw ajoute 1 au kvno)
  if [[ "$1" == 1 ]]; then
    printf 'addprinc -pw %s krbtgt/%s@%s\nmodprinc -kvno 1 krbtgt/%s@%s\n' "$(sec a "trust|$T|$B|1")" "$T" "$B" "$T" "$B" | kadmin_t b "$B" >/dev/null
  else
    printf 'cpw -pw %s krbtgt/%s@%s\n' "$(sec a "trust|$T|$B|$1")" "$T" "$B" | kadmin_t b "$B" >/dev/null
  fi
}
cross() { # le principal run/p1@BETA demande un ticket de hive/hms.t.svc@TRUST
  printf '[libdefaults]\n  default_realm = %s\n  udp_preference_limit = 1\n  dns_lookup_kdc = false\n  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96\n[realms]\n  %s = {\n    kdc = %s:8888\n  }\n  %s = {\n    kdc = %s:8888\n  }\n[capaths]\n  %s = {\n    %s = .\n  }\n' \
    "$B" "$B" "$NET-b" "$T" "$NET-t" "$B" "$T" > "$W/cc/krb5.conf"
  rm -f "$W/cc/cache"
  # Le mot de passe par stdin (jamais dans les arguments de docker, lisibles par ps et docker inspect).
  docker run --rm -i --network "$NET" "${PSA[@]}" --tmpfs /tmp -e KRB5_CONFIG=/cc/krb5.conf -e KRB5CCNAME=FILE:/cc/cache \
    -v "$W/cc:/cc" --entrypoint bash "$IMAGE" -c "kinit run/p1 >/dev/null && kvno hive/hms.t.svc@$T 2>&1 && klist -e 2>&1" \
    <<<"$(sec b "principal|run/p1@$B|1")"
}
out="$(cross)" && fail "ticket inter-realms délivré SANS clé chez le partenaire"
ok "confiance : refusée tant que le partenaire n'a pas posé le mot de passe"
partner_key 1
out="$(cross)" || fail "kvno 1 (précédent) : $out"
grep -q "krbtgt/$T@$B" <<<"$out" && grep -A1 "hive/hms.t.svc@$T" <<<"$out" | grep -q 'aes256-cts-hmac-sha1-96, aes256-cts-hmac-sha1-96' \
  && ok "confiance : run/p1@$B obtient hive/hms.t.svc@$T par krbtgt/$T@$B, AES256, au kvno précédent (1)" || fail "kvno 1 : $out"
partner_key 2
out="$(cross)" && ok "confiance : au kvno courant (2) aussi" || fail "kvno 2 : $out"
partner_key 3
out="$(cross)" && fail "kvno 3 accepté alors que le KDC ne sert que 1 et 2"
ok "confiance : un mot de passe que le KDC ne sert pas est refusé (kvno 3)"
refused bad4 "" "" 'confiance refusée' "$B:out:1" && ok "confiance : sens out refusé" || fail "sens out accepté"
refused bad5 "" "" 'confiance refusée' "$B:both:1" && ok "confiance : sens both refusé" || fail "sens both accepté"
refused bad6 "" "" 'confiance refusée' "ACME.GRAAL.TEST:in:1" && ok "confiance : partenaire = realm refusé" || fail "partenaire = realm accepté"
refused bad7 "" "" 'confiance refusée' "$B:in:3:1" && ok "confiance : précédent ≠ kvno - 1 refusé" || fail "précédent faux accepté"
refused bad9 "" "" 'confiance refusée' "OTHER.GRAAL:in:1" && ok "confiance : un realm de graal (*.GRAAL) refusé" || fail "*.GRAAL accepté"
refused bad10 "" "" 'confiance refusée' "AD..ACME:in:1" && ok "confiance : label DNS vide refusé" || fail "label vide accepté"
refused bad8 "" "" 'plus de 5 confiances' "P1.T:in:1 P2.T:in:1 P3.T:in:1 P4.T:in:1 P5.T:in:1 P6.T:in:1" && ok "confiance : 6 confiances refusées" \
  || fail "6 confiances acceptées"
echo "smoke kdc : vert"
