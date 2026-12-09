#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Keycloak à DEUX répliques sur k3d (registre F9.3, 2026-10-10) : le pendant, pour l'identité, de
# deux-repliques.sh (graal-api). C'est la preuve qu'exige `keycloakx.replicas: 2` dans
# deploy/keycloak/values-{dev,prod}.yaml.
#
#   dev/k3d/platform/up.sh                     # avec values-dev.yaml : keycloakx.replicas 2
#   dev/verrou.sh pile-a 30m -- dev/k3d/platform/checks/keycloak-deux-repliques.sh
#
# K1  deux pods Keycloak prêts, PodDisruptionBudget `graal-keycloak` rendu (maxUnavailable 1)
# K2  le cache distribué est FORMÉ : chaque pod a journalisé une vue de cluster Infinispan/JGroups à
#     DEUX membres (ISPN000094 … (2)) — sans elle, deux Keycloak sont deux îlots de sessions
# K3  le PDB TIENT : l'éviction d'un pod est acceptée (201), celle du second, pendant que le premier
#     est absent, est REFUSÉE (429) — c'est ce qu'un `kubectl drain` rencontrerait
# K4  aucune coupure : sonde continue À TRAVERS l'ingress (jeton client_credentials du client
#     `graal-seed` ET connexion d'utilisateur `platform-admin`, alternés) pendant qu'on évince
#     UN pod, qu'il revient, puis qu'on évince L'AUTRE — 0 échec attendu
# K5  la SESSION survit : un refresh_token obtenu AVANT les deux évictions est encore accepté
#     APRÈS (les deux pods ont été remplacés : la session n'a pu passer que par le cache distribué
#     ou par la base — sessions persistantes de Keycloak 26)
# K6  vue de cluster à deux membres sur les DEUX pods remplacés
#
# Aucun secret ne passe par la ligne de commande : le secret du client et le mot de passe sont lus
# dans le Secret `graal-app-secrets` DU CLUSTER (la source que Keycloak a importée — dev/.env peut
# ne plus lui correspondre) et passés à curl par stdin. Rien n'est publié sur l'hôte : un
# port-forward éphémère vers l'ingress, refermé à la sortie. Contexte k3d-graal seul.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
verrou_attendu pile-a
need kubectl curl jq python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
SEL="app.kubernetes.io/name=keycloakx"
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }

TMP="$(mktemp -d)"
PIDS="$TMP/pids"; : > "$PIDS"
# `|| true` : un PID déjà sorti fait rendre 123 à xargs, et sous `set -e` ce code devenait celui du script.
trap '{ [ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"; } || true; rm -rf "$TMP"' EXIT

VERTS=0 ROUGES=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

prets() { kx -n "$NS" get pods -l "$SEL" --field-selector=status.phase=Running \
  -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==true)]}{.metadata.name}{"\n"}{end}'; }
attendre_deux() { # <délai en s>
  local fin=$((SECONDS + $1))
  while [ "$SECONDS" -lt "$fin" ]; do
    [ "$(prets | grep -c .)" -eq 2 ] && return 0
    sleep 2
  done
  return 1
}
# Dernière vue de cluster Infinispan d'un pod : « ISPN000094: Received new cluster view for channel
# ISPN: [a|3] (2) [a, b] » → le nombre entre parenthèses.
# (Les noms de membres portent eux-mêmes des parenthèses, « graal-keycloak-0-53360(v=16.0.14) » :
# on prend le nombre qui suit le `]` de l'identifiant de vue.)
vue() { kx -n "$NS" logs "$1" -c keycloak 2>/dev/null \
  | grep -oE 'ISPN000094: .*\] \([0-9]+\)' | tail -1 | sed -E 's/.*\] \(([0-9]+)\)$/\1/' || true; }
vues_a_deux() { # <délai en s> : chaque pod prêt a une vue à 2 membres
  local fin=$((SECONDS + $1)) p ok
  while [ "$SECONDS" -lt "$fin" ]; do
    ok=1
    for p in $(prets); do [ "$(vue "$p")" = 2 ] || ok=0; done
    [ "$ok" = 1 ] && [ "$(prets | grep -c .)" -eq 2 ] && return 0
    sleep 3
  done
  return 1
}
evincer() { # <pod> → code HTTP de l'éviction (201 accepté, 429 refusé par le PDB)
  kx create --raw "/api/v1/namespaces/$NS/pods/$1/eviction" -f - <<EOF >/dev/null 2>"$TMP/evict.err" && echo 201 && return
{"apiVersion":"policy/v1","kind":"Eviction","metadata":{"name":"$1","namespace":"$NS"}}
EOF
  if grep -qiE '429|disruption budget|TooManyRequests' "$TMP/evict.err"; then echo 429; else echo "erreur:$(head -c 200 "$TMP/evict.err")"; fi
}

# ── K1 ──────────────────────────────────────────────────────────────────────────────────────────
mapfile -t KC < <(prets)
verdict "$([ "${#KC[@]}" -eq 2 ] && echo 0 || echo 1)" "K1 deux pods Keycloak prêts : ${KC[*]:-aucun}"
pdb="$(kx -n "$NS" get pdb graal-keycloak -o jsonpath='{.spec.maxUnavailable}' 2>/dev/null || true)"
verdict "$([ "$pdb" = 1 ] && echo 0 || echo 1)" "K1 PodDisruptionBudget graal-keycloak rendu (maxUnavailable=${pdb:-absent})"
[ "${#KC[@]}" -eq 2 ] || die "il faut deux répliques prêtes (keycloakx.replicas: 2, puis dev/k3d/platform/up.sh)"

# ── K2 ──────────────────────────────────────────────────────────────────────────────────────────
rc=0; vues_a_deux 60 || rc=1
verdict "$rc" "K2 cache distribué formé : vue Infinispan à 2 membres sur ${KC[0]} ($(vue "${KC[0]}")) et ${KC[1]} ($(vue "${KC[1]}"))"
for p in "${KC[@]}"; do
  kx -n "$NS" logs "$p" -c keycloak 2>/dev/null | grep -E 'ISPN000094|JGRP|jdbc-ping|cache-stack' | tail -2 | sed "s/^/    $p │ /" || true
done

# ── Secrets lus dans le cluster, jamais affichés ────────────────────────────────────────────────
sec() { kx -n "$NS" get secret graal-app-secrets -o jsonpath="{.data.$1}" | base64 -d; }
sec GRAAL_SEED_CLIENT_SECRET > "$TMP/seed"; chmod 600 "$TMP/seed"
sec PLATFORM_ADMIN_PASSWORD > "$TMP/pa"; chmod 600 "$TMP/pa"
[ -s "$TMP/seed" ] && [ -s "$TMP/pa" ] || die "Secret graal-app-secrets incomplet sur k3d"

# ── L'ingress, comme un client réel ─────────────────────────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
LP="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')"
# kubectl DIRECTEMENT, détaché, descripteur 9 fermé (règle des verrous, dev/CLAUDE.md).
setsid kubectl --context "$K3D_CONTEXT" -n "${INGRESS_SVC%/*}" port-forward "svc/${INGRESS_SVC#*/}" "$LP:443" >/dev/null 2>&1 9>&- &
echo "$!" >> "$PIDS"
for _ in $(seq 1 50); do ( exec 3<>"/dev/tcp/127.0.0.1/$LP" ) 2>/dev/null && break; sleep 0.2; done
kx -n "$NS" get secret graal-identity-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$TMP/ca.crt"
TOKEN_URL="https://identity.$DOMAIN:$LP/realms/admin/protocol/openid-connect/token"
kc() { curl -sS --max-time 8 --cacert "$TMP/ca.crt" --resolve "identity.$DOMAIN:$LP:127.0.0.1" "$@"; }
jeton_machine() { kc -o "$TMP/r.json" -w '%{http_code}' -X POST "$TOKEN_URL" \
  --data-urlencode grant_type=client_credentials --data-urlencode client_id=graal-seed \
  --data-urlencode "client_secret@$TMP/seed" 2>/dev/null || echo 000; }
connexion() { kc -o "$TMP/r.json" -w '%{http_code}' -X POST "$TOKEN_URL" \
  --data-urlencode grant_type=password --data-urlencode client_id=graal-ui \
  --data-urlencode username=platform-admin --data-urlencode "password@$TMP/pa" 2>/dev/null || echo 000; }

c1="$(jeton_machine)"; c2="$(connexion)"
verdict "$([ "$c1" = 200 ] && [ "$c2" = 200 ] && echo 0 || echo 1)" "K4 avant : jeton machine $c1, connexion platform-admin $c2 (à travers l'ingress)"
[ "$c2" = 200 ] && jq -r '.refresh_token' "$TMP/r.json" > "$TMP/refresh"

# ── K4 : sonde continue ─────────────────────────────────────────────────────────────────────────
SONDE="$TMP/sonde"
(
  i=0; fin=$((SECONDS + 900))
  while [ "$SECONDS" -lt "$fin" ] && [ ! -f "$SONDE.stop" ]; do
    if [ $((i % 2)) -eq 0 ]; then c="$(jeton_machine)"; t=m; else c="$(connexion)"; t=u; fi
    printf '%s %s %s\n' "$(date -u +%H:%M:%S)" "$t" "$c" >> "$SONDE"
    i=$((i + 1)); sleep 0.25
  done
) &
SONDE_PID=$!
echo "$SONDE_PID" >> "$PIDS"
sleep 5

# ── K3 + K4 : éviction de l'un, refus de l'autre, retour, puis éviction de l'autre ──────────────
DEBUT="$(date -u +%H:%M:%S)"
e1="$(evincer "${KC[0]}")"
sleep 1
e2="$(evincer "${KC[1]}")"
verdict "$([ "$e1" = 201 ] && [ "$e2" = 429 ] && echo 0 || echo 1)" \
  "K3 PDB : éviction de ${KC[0]} → $e1 (attendu 201), éviction simultanée de ${KC[1]} → $e2 (attendu 429)"
rc=0; attendre_deux 420 || rc=1
verdict "$rc" "K4 ${KC[0]} remplacé et prêt (StatefulSet)"
vues_a_deux 120 || true
e3="$(evincer "${KC[1]}")"
verdict "$([ "$e3" = 201 ] && echo 0 || echo 1)" "K3 éviction de ${KC[1]} une fois ${KC[0]} revenu → $e3 (attendu 201)"
rc=0; attendre_deux 420 || rc=1
verdict "$rc" "K4 ${KC[1]} remplacé et prêt"
sleep 5
touch "$SONDE.stop"; wait "$SONDE_PID" 2>/dev/null || true
FIN="$(date -u +%H:%M:%S)"
total="$(wc -l < "$SONDE")"; ko="$(awk '$3 != 200' "$SONDE" | wc -l)"
codes="$(awk '$3 != 200 {print $2"×"$3}' "$SONDE" | sort | uniq -c | awk '{printf "%s %s ", $1, $2}')"
verdict "$([ "$total" -gt 40 ] && [ "$ko" -eq 0 ] && echo 0 || echo 1)" \
  "K4 aucune coupure de $DEBUT à $FIN UTC : $ko échec(s) sur $total demandes (jetons machine + connexions)${codes:+ — $codes}"

# ── K5 : la session d'AVANT est encore valable ─────────────────────────────────────────────────
if [ -s "$TMP/refresh" ]; then
  c="$(kc -o "$TMP/r2.json" -w '%{http_code}' -X POST "$TOKEN_URL" --data-urlencode grant_type=refresh_token \
        --data-urlencode client_id=graal-ui --data-urlencode "refresh_token@$TMP/refresh" 2>/dev/null || echo 000)"
  verdict "$([ "$c" = 200 ] && echo 0 || echo 1)" "K5 refresh_token d'avant les deux évictions accepté après : $c$( [ "$c" = 200 ] || printf ' (%s)' "$(jq -r '.error_description // .error // empty' "$TMP/r2.json" 2>/dev/null)")"
else
  verdict 1 "K5 pas de refresh_token initial (connexion d'avant en échec)"
fi

# ── K6 ──────────────────────────────────────────────────────────────────────────────────────────
rc=0; vues_a_deux 120 || rc=1
mapfile -t KC2 < <(prets)
verdict "$rc" "K6 après remplacement : vue à 2 membres sur ${KC2[0]:-?} ($(vue "${KC2[0]:-x}")) et ${KC2[1]:-?} ($(vue "${KC2[1]:-x}"))"

printf '\n%s verts, %s rouges\n' "$VERTS" "$ROUGES"
[ "$ROUGES" -eq 0 ]
