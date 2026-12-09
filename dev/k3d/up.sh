#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Cluster k3d local « graal » : k3s épinglé (même mineure que les clusters cibles), sans traefik,
# registre local k3d-graal-registry, namespaces graal / graal-run (PSA restricted), SA + Role du
# scheduler (manifests/), kubeconfig restreint de graal-api, puis vérifications RBAC et PSA réelles.
# Idempotent. Ne change JAMAIS le contexte kubectl courant : tout passe par --context k3d-graal.
# Usage : dev/k3d/up.sh            Surcharges (dev/.env ou env) : GRAAL_K3S_IMAGE, GRAAL_REGISTRY_PORT, GRAAL_K3D_API_PORT
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

# setting(), registry_port(), CHECK_IMAGE_SRC et check_image() viennent de lib/common.sh.
K3S_IMAGE="$(setting GRAAL_K3S_IMAGE rancher/k3s:v1.31.14-k3s1)"
REGISTRY_NAME="k3d-graal-registry"
REGISTRY_IMAGE="$(setting GRAAL_REGISTRY_IMAGE docker.io/library/registry:2.8.3)"
REGISTRY_PORT="$(registry_port)"
API_PORT="$(setting GRAAL_K3D_API_PORT 6550)"
SA_KUBECONFIG="$DEV_DIR/k3d/graal-api.kubeconfig"
SA_REF="system:serviceaccount:graal:graal-api"

need docker k3d kubectl jq ss

k() { kubectl --context "$K3D_CONTEXT" "$@"; }
k_api() { kubectl --kubeconfig "$SA_KUBECONFIG" "$@"; }   # en tant que SA graal-api
port_free() { ! ss -Htln "sport = :$1" | grep -q .; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

ensure_registry() {
  if k3d registry list -o json | jq -e --arg n "$REGISTRY_NAME" '.[] | select(.name == $n)' >/dev/null; then
    [ "$(docker inspect -f '{{.State.Running}}' "$REGISTRY_NAME")" = "true" ] || docker start "$REGISTRY_NAME" >/dev/null
    local actual
    actual="$(docker port "$REGISTRY_NAME" 5000/tcp | head -1 | sed 's/.*://')"
    [ "$actual" = "$REGISTRY_PORT" ] || die "$REGISTRY_NAME existe déjà sur le port $actual (attendu $REGISTRY_PORT) : dev/k3d/down.sh puis relancer"
  else
    port_free "$REGISTRY_PORT" || die "port $REGISTRY_PORT occupé : définir GRAAL_REGISTRY_PORT=<port libre> dans dev/.env"
    log "création du registre $REGISTRY_NAME (127.0.0.1:$REGISTRY_PORT)"
    k3d registry create "${REGISTRY_NAME#k3d-}" --image "$REGISTRY_IMAGE" --port "127.0.0.1:$REGISTRY_PORT" >/dev/null
  fi
  ok "registre $REGISTRY_NAME → hôte localhost:$REGISTRY_PORT"
}

ensure_cluster() {
  if k3d cluster list -o json | jq -e --arg n "$K3D_CLUSTER" '.[] | select(.name == $n)' >/dev/null; then
    log "cluster $K3D_CLUSTER déjà présent : démarrage si arrêté"
    k3d cluster start "$K3D_CLUSTER" >/dev/null
  else
    port_free "$API_PORT" || die "port $API_PORT occupé : définir GRAAL_K3D_API_PORT=<port libre> dans dev/.env"
    local reg
    reg="$(mktemp)"
    # Même référence d'image côté hôte (docker push localhost:<port>/…) et côté pods.
    cat > "$reg" <<EOF
mirrors:
  "localhost:$REGISTRY_PORT":
    endpoint:
      - http://$REGISTRY_NAME:5000
EOF
    log "création du cluster $K3D_CLUSTER ($K3S_IMAGE, API 127.0.0.1:$API_PORT)"
    k3d cluster create "$K3D_CLUSTER" \
      --image "$K3S_IMAGE" \
      --servers 1 --agents 0 \
      --api-port "127.0.0.1:$API_PORT" \
      --k3s-arg "--disable=traefik@server:0" \
      --registry-use "$REGISTRY_NAME:$REGISTRY_PORT" \
      --registry-config "$reg" \
      --kubeconfig-update-default --kubeconfig-switch-context=false \
      --wait --timeout 300s
    rm -f "$reg"
  fi
  k wait --for=condition=Ready node --all --timeout=180s >/dev/null
  k -n kube-system rollout status deploy/coredns --timeout=180s >/dev/null
  local version
  version="$(k get nodes -o jsonpath='{.items[0].status.nodeInfo.kubeletVersion}')"
  [ "$version" = "$(printf '%s' "${K3S_IMAGE##*:}" | sed 's/-k3s/+k3s/')" ] \
    || warn "kubelet $version ≠ image demandée $K3S_IMAGE (cluster créé avant un changement d'image ? dev/k3d/down.sh && dev/k3d/up.sh)"
  if k -n kube-system get deploy traefik >/dev/null 2>&1; then die "traefik est présent alors qu'il doit être désactivé"; fi
  ok "cluster $K3D_CLUSTER prêt (contexte $K3D_CONTEXT, k8s $version, sans traefik)"
}

apply_manifests() {
  k apply -f "$DEV_DIR/k3d/manifests/" >/dev/null
  ok "manifests appliqués : namespaces graal + graal-run (PSA restricted), SA graal-api / graal-runner, Role graal-scheduler"
}

write_sa_kubeconfig() {
  # L'implémentation vit dans dev/lib/common.sh depuis le 2026-09-26 : `dev/k3d/platform/up.sh`
  # en a besoin AUSSI (tout redéploiement du chart recrée le ServiceAccount et périme le jeton),
  # et deux copies de la même écriture de kubeconfig, c'est une qui dérive.
  write_sa_kubeconfig_lib "$K3D_CONTEXT" "$SA_KUBECONFIG" \
    || die "impossible d'émettre un jeton pour le SA graal-api (SA absent ?)"
  ok "kubeconfig de graal-api → ${SA_KUBECONFIG#"$REPO_ROOT"/} (namespace graal-run)"
}

check_rbac() {
  local spec ns verb res allowed=0 refused=0
  # attendu : autorisé
  # Miroir de l'infra (platform/graal-runtime) : voir k3d/manifests/20-role-graal-scheduler.yaml.
  for spec in "graal-run delete pods" "graal-run get pods/log" "graal-run create secrets" \
              "graal-run list configmaps" "graal-run delete configmaps" "graal-run create jobs.batch" \
              "graal-run delete jobs.batch" "graal-run patch deployments.apps" "graal-run watch events" \
              "graal-run create networkpolicies.networking.k8s.io" \
              "graal-run delete networkpolicies.networking.k8s.io" \
              "graal-run get serviceaccounts/graal-runner" "graal-run list resourcequotas"; do
    read -r ns verb res <<<"$spec"
    k auth can-i "$verb" "$res" -n "$ns" --as="$SA_REF" >/dev/null || die "RBAC : $SA_REF devrait pouvoir « $verb $res » dans $ns"
    allowed=$((allowed + 1))
  done
  # attendu : refusé (pas de droits hors graal-run, rien de cluster-scoped, pas d'escalade)
  for spec in "graal create pods" "default create pods" "graal-run create rolebindings" "graal-run create serviceaccounts" \
              "graal-run update jobs.batch" "graal-run patch networkpolicies.networking.k8s.io" \
              "graal-run create pods" "graal-run patch configmaps" "graal-run list secrets" \
              "graal-run deletecollection configmaps" "graal-run deletecollection jobs.batch" \
              "graal-run update networkpolicies.networking.k8s.io" "graal-run get serviceaccounts/default" \
              "- create namespaces" "- list nodes"; do
    read -r ns verb res <<<"$spec"
    if [ "$ns" = "-" ]; then
      if k auth can-i "$verb" "$res" --as="$SA_REF" >/dev/null 2>&1; then die "RBAC : $SA_REF ne doit PAS pouvoir « $verb $res »"; fi
    elif k auth can-i "$verb" "$res" -n "$ns" --as="$SA_REF" >/dev/null 2>&1; then
      die "RBAC : $SA_REF ne doit PAS pouvoir « $verb $res » dans $ns"
    fi
    refused=$((refused + 1))
  done
  ok "RBAC : graal-api limité à graal-run ($allowed autorisations attendues, $refused refus attendus ; NetworkPolicy : create/delete, ni update ni patch — PR infra #756)"
}

push_check_image() {
  docker image inspect "$CHECK_IMAGE_SRC" >/dev/null 2>&1 || docker pull -q "$CHECK_IMAGE_SRC" >/dev/null
  docker tag "$CHECK_IMAGE_SRC" "localhost:$REGISTRY_PORT/$CHECK_IMAGE_SRC"
  docker push -q "localhost:$REGISTRY_PORT/$CHECK_IMAGE_SRC" >/dev/null
  CHECK_IMAGE="$(check_image)"
  ok "image de contrôle poussée : $CHECK_IMAGE"
}

render() { sed "s|\${CHECK_IMAGE}|$CHECK_IMAGE|g" "$DEV_DIR/k3d/checks/$1"; }

check_psa() {
  local out
  # Créés par le contexte ADMIN : l'admission PSA vaut quel que soit le créateur, et graal-api n'a
  # plus `create pods` depuis l'alignement du Role sur l'infra (2026-10-02, lot 2 de graal-wt-c6) —
  # il crée des Jobs. Avant, le refus RBAC passait pour un « refus inattendu » (web-live rouge).
  # 1. pod privilégié : doit être refusé à l'admission
  if out="$(render psa-privileged-pod.yaml | k create -f - 2>&1)"; then
    k -n graal-run delete pod psa-check-privileged --wait=false >/dev/null 2>&1 || true
    die "PSA : un pod privilégié a été ADMIS dans graal-run"
  fi
  grep -q 'violates PodSecurity "restricted' <<<"$out" || die "PSA : refus inattendu du pod privilégié : $out"
  ok "PSA : pod privilégié REJETÉ dans graal-run ($(grep -o 'violates PodSecurity "[^"]*"' <<<"$out"))"

  # 2. pod restricted : doit tourner jusqu'au bout
  k -n graal-run delete pod psa-check-restricted --ignore-not-found --wait=true >/dev/null
  render psa-restricted-pod.yaml | k create -f - >/dev/null
  if ! k -n graal-run wait --for=jsonpath='{.status.phase}'=Succeeded pod/psa-check-restricted --timeout=180s >/dev/null; then
    k -n graal-run describe pod psa-check-restricted >&2 || true
    die "PSA : le pod restricted n'a pas terminé en Succeeded"
  fi
  out="$(k -n graal-run logs psa-check-restricted)"
  grep -q graal-psa-restricted-ok <<<"$out" || die "PSA : sortie inattendue du pod restricted : $out"
  if k -n graal-run get pod psa-check-restricted -o jsonpath='{.spec.volumes[*].name}' | grep -q kube-api-access; then
    die "graal-runner : un jeton de ServiceAccount est monté (automountServiceAccountToken: false attendu)"
  fi
  k -n graal-run delete pod psa-check-restricted --wait=false >/dev/null
  ok "PSA : pod restricted (runAsNonRoot, drop ALL, seccomp RuntimeDefault) → Succeeded, sans jeton SA ($(head -1 <<<"$out" | cut -d' ' -f1))"
}

# Après un redémarrage de Docker, le démon relance les conteneurs k3d SANS repasser par
# `k3d cluster start` : le ConfigMap coredns ne garde que le nœud, et les pods perdent
# host.k3d.internal (Keycloak, S3 de la stack compose) et le registre — smoke I8 rouge, mesuré le
# 2026-09-28. On remet les deux entrées si elles manquent, puis on attend qu'un pod les résolve.
ensure_host_dns() {
  local hosts gw reg node api_ip api_ligne=""
  hosts="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  # Le conteneur graal-api de la boucle (dev/api-image.sh) a une IP fixe sur k3d-graal : les pods
  # des jobs le rappellent par `graal-api.k3d.internal` (GRAAL_API_INTERNAL_URL). Perdue elle aussi
  # au redémarrage de Docker — on la remet si le conteneur existe.
  api_ip="$(docker inspect "graal-api-local-$(setting GRAAL_API_LOCAL_PORT 8080)" \
    -f "{{with index .NetworkSettings.Networks \"k3d-$K3D_CLUSTER\"}}{{.IPAddress}}{{end}}" 2>/dev/null || true)"
  [ -z "$api_ip" ] || api_ligne="$api_ip graal-api.k3d.internal"
  if grep -q ' host\.k3d\.internal$' <<<"$hosts" && grep -q " $REGISTRY_NAME\$" <<<"$hosts" \
     && { [ -z "$api_ligne" ] || grep -qx "$api_ligne" <<<"$hosts"; }; then
    ok "CoreDNS résout host.k3d.internal et $REGISTRY_NAME${api_ligne:+ et graal-api.k3d.internal}"
    return
  fi
  gw="$(host_gateway_ip "k3d-$K3D_CLUSTER")"
  reg="$(docker inspect "$REGISTRY_NAME" -f "{{(index .NetworkSettings.Networks \"k3d-$K3D_CLUSTER\").IPAddress}}")"
  [ -n "$gw" ] && [ -n "$reg" ] || die "passerelle ($gw) ou IP du registre ($reg) introuvable sur le réseau k3d-$K3D_CLUSTER"
  node="$(grep -v -e ' host\.k3d\.internal$' -e " $REGISTRY_NAME\$" -e ' graal-api\.k3d\.internal$' <<<"$hosts")"
  warn "CoreDNS a perdu host.k3d.internal / $REGISTRY_NAME / graal-api.k3d.internal (Docker redémarré ?) : réinjection"
  k -n kube-system patch cm coredns --type merge \
    -p "$(jq -n --arg v "$(printf '%s\n%s host.k3d.internal\n%s %s' "$node" "$gw" "$reg" "$REGISTRY_NAME"; [ -z "$api_ligne" ] || printf '\n%s' "$api_ligne")" '{data:{NodeHosts:$v}}')" >/dev/null
  k -n kube-system rollout restart deploy/coredns >/dev/null
  k -n kube-system rollout status deploy/coredns --timeout=180s >/dev/null
  # Le kubelet met jusqu'à ~60 s à propager le ConfigMap (constaté : un premier essai juste après
  # le redémarrage échoue encore) : on sonde depuis un vrai pod jusqu'à ce qu'il résolve.
  local i out
  for i in $(seq 1 12); do
    out="$(k -n kube-system run "dns-check-$i" --rm -i --restart=Never --quiet --image="$(check_image)" \
      --command -- nslookup host.k3d.internal 2>/dev/null || true)"
    if grep -q "$gw" <<<"$out"; then
      ok "CoreDNS : host.k3d.internal → $gw, $REGISTRY_NAME → $reg (réinjectés)"
      return
    fi
    sleep 10
  done
  die "CoreDNS ne voit toujours pas host.k3d.internal après 120 s"
}

main() {
  ensure_registry
  ensure_cluster
  apply_manifests
  write_sa_kubeconfig
  check_rbac
  push_check_image
  # APRÈS push_check_image : la sonde DNS tourne dans un pod qui tire `check_image` du registre
  # local. Sur un cluster NEUF (CI, R1.4, 2026-09-29), l'image n'y était pas encore : 12 sondes en
  # échec de tirage, 14 min, puis « CoreDNS ne voit toujours pas host.k3d.internal » — alors que
  # rien n'était perdu. Le tirage par le nœud passe par le DNS de Docker, pas par CoreDNS.
  ensure_host_dns
  check_psa
  printf '%s\n' "${C_GREEN}${C_BOLD}k3d graal OK${C_OFF} — kubectl --context $K3D_CONTEXT … (contexte courant inchangé : $(kubectl config current-context 2>/dev/null || echo aucun))"
}

main
