#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Local k3d cluster "graal": pinned k3s (same minor as the target clusters), without traefik,
# local registry k3d-graal-registry, namespaces graal / graal-run (PSA restricted), SA + Role of the
# scheduler (manifests/), restricted kubeconfig of graal-api, then real RBAC and PSA verifications.
# Idempotent. NEVER changes the current kubectl context: everything goes through --context k3d-graal.
# Usage: dev/k3d/up.sh            Overrides (dev/.env or env): GRAAL_K3S_IMAGE, GRAAL_REGISTRY_PORT, GRAAL_K3D_API_PORT
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

# setting(), registry_port(), CHECK_IMAGE_SRC and check_image() come from lib/common.sh.
K3S_IMAGE="$(setting GRAAL_K3S_IMAGE rancher/k3s:v1.31.14-k3s1)"
REGISTRY_NAME="k3d-graal-registry"
REGISTRY_IMAGE="$(setting GRAAL_REGISTRY_IMAGE docker.io/library/registry:2.8.3)"
REGISTRY_PORT="$(registry_port)"
API_PORT="$(setting GRAAL_K3D_API_PORT 6550)"
SA_KUBECONFIG="$DEV_DIR/k3d/graal-api.kubeconfig"
SA_REF="system:serviceaccount:graal:graal-api"

need docker k3d kubectl jq ss

k() { kubectl --context "$K3D_CONTEXT" "$@"; }
k_api() { kubectl --kubeconfig "$SA_KUBECONFIG" "$@"; }   # as the graal-api SA
port_free() { ! ss -Htln "sport = :$1" | grep -q .; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

ensure_registry() {
  if k3d registry list -o json | jq -e --arg n "$REGISTRY_NAME" '.[] | select(.name == $n)' >/dev/null; then
    [ "$(docker inspect -f '{{.State.Running}}' "$REGISTRY_NAME")" = "true" ] || docker start "$REGISTRY_NAME" >/dev/null
    local actual
    actual="$(docker port "$REGISTRY_NAME" 5000/tcp | head -1 | sed 's/.*://')"
    [ "$actual" = "$REGISTRY_PORT" ] || die "$REGISTRY_NAME already exists on port $actual (expected $REGISTRY_PORT): dev/k3d/down.sh then rerun"
  else
    port_free "$REGISTRY_PORT" || die "port $REGISTRY_PORT in use: set GRAAL_REGISTRY_PORT=<free port> in dev/.env"
    log "creating the registry $REGISTRY_NAME (127.0.0.1:$REGISTRY_PORT)"
    k3d registry create "${REGISTRY_NAME#k3d-}" --image "$REGISTRY_IMAGE" --port "127.0.0.1:$REGISTRY_PORT" >/dev/null
  fi
  ok "registry $REGISTRY_NAME → host localhost:$REGISTRY_PORT"
}

ensure_cluster() {
  if k3d cluster list -o json | jq -e --arg n "$K3D_CLUSTER" '.[] | select(.name == $n)' >/dev/null; then
    log "cluster $K3D_CLUSTER already present: starting it if stopped"
    k3d cluster start "$K3D_CLUSTER" >/dev/null
  else
    port_free "$API_PORT" || die "port $API_PORT in use: set GRAAL_K3D_API_PORT=<free port> in dev/.env"
    local reg
    reg="$(mktemp)"
    # Same image reference on the host side (docker push localhost:<port>/…) and on the pod side.
    cat > "$reg" <<EOF
mirrors:
  "localhost:$REGISTRY_PORT":
    endpoint:
      - http://$REGISTRY_NAME:5000
EOF
    log "creating the cluster $K3D_CLUSTER ($K3S_IMAGE, API 127.0.0.1:$API_PORT)"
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
    || warn "kubelet $version ≠ requested image $K3S_IMAGE (cluster created before an image change? dev/k3d/down.sh && dev/k3d/up.sh)"
  if k -n kube-system get deploy traefik >/dev/null 2>&1; then die "traefik is present although it must be disabled"; fi
  ok "cluster $K3D_CLUSTER ready (context $K3D_CONTEXT, k8s $version, without traefik)"
}

apply_manifests() {
  k apply -f "$DEV_DIR/k3d/manifests/" >/dev/null
  ok "manifests applied: namespaces graal + graal-run (PSA restricted), SA graal-api / graal-runner, Role graal-scheduler"
}

write_sa_kubeconfig() {
  # The implementation lives in dev/lib/common.sh since 2026-09-26: `dev/k3d/platform/up.sh`
  # needs it TOO (any redeployment of the chart re-creates the ServiceAccount and expires the token),
  # and with two copies of the same kubeconfig writing, one of them drifts.
  write_sa_kubeconfig_lib "$K3D_CONTEXT" "$SA_KUBECONFIG" \
    || die "cannot issue a token for the graal-api SA (SA missing?)"
  ok "kubeconfig of graal-api → ${SA_KUBECONFIG#"$REPO_ROOT"/} (namespace graal-run)"
}

check_rbac() {
  local spec ns verb res allowed=0 refused=0
  # expected: allowed
  # Mirror of the infrastructure (platform/graal-runtime): see k3d/manifests/20-role-graal-scheduler.yaml.
  for spec in "graal-run delete pods" "graal-run get pods/log" "graal-run create secrets" \
              "graal-run list configmaps" "graal-run delete configmaps" "graal-run create jobs.batch" \
              "graal-run delete jobs.batch" "graal-run patch deployments.apps" "graal-run watch events" \
              "graal-run create networkpolicies.networking.k8s.io" \
              "graal-run delete networkpolicies.networking.k8s.io" \
              "graal-run get serviceaccounts/graal-runner" "graal-run list resourcequotas"; do
    read -r ns verb res <<<"$spec"
    k auth can-i "$verb" "$res" -n "$ns" --as="$SA_REF" >/dev/null || die "RBAC: $SA_REF should be able to '$verb $res' in $ns"
    allowed=$((allowed + 1))
  done
  # expected: refused (no permissions outside graal-run, nothing cluster-scoped, no escalation)
  for spec in "graal create pods" "default create pods" "graal-run create rolebindings" "graal-run create serviceaccounts" \
              "graal-run update jobs.batch" "graal-run patch networkpolicies.networking.k8s.io" \
              "graal-run create pods" "graal-run patch configmaps" "graal-run list secrets" \
              "graal-run deletecollection configmaps" "graal-run deletecollection jobs.batch" \
              "graal-run update networkpolicies.networking.k8s.io" "graal-run get serviceaccounts/default" \
              "- create namespaces" "- list nodes"; do
    read -r ns verb res <<<"$spec"
    if [ "$ns" = "-" ]; then
      if k auth can-i "$verb" "$res" --as="$SA_REF" >/dev/null 2>&1; then die "RBAC: $SA_REF must NOT be able to '$verb $res'"; fi
    elif k auth can-i "$verb" "$res" -n "$ns" --as="$SA_REF" >/dev/null 2>&1; then
      die "RBAC: $SA_REF must NOT be able to '$verb $res' in $ns"
    fi
    refused=$((refused + 1))
  done
  ok "RBAC: graal-api limited to graal-run ($allowed expected authorizations, $refused expected refusals; NetworkPolicy: create/delete, neither update nor patch — infra PR #756)"
}

push_check_image() {
  docker image inspect "$CHECK_IMAGE_SRC" >/dev/null 2>&1 || docker pull -q "$CHECK_IMAGE_SRC" >/dev/null
  docker tag "$CHECK_IMAGE_SRC" "localhost:$REGISTRY_PORT/$CHECK_IMAGE_SRC"
  docker push -q "localhost:$REGISTRY_PORT/$CHECK_IMAGE_SRC" >/dev/null
  CHECK_IMAGE="$(check_image)"
  ok "check image pushed: $CHECK_IMAGE"
}

render() { sed "s|\${CHECK_IMAGE}|$CHECK_IMAGE|g" "$DEV_DIR/k3d/checks/$1"; }

check_psa() {
  local out
  # Created by the ADMIN context: PSA admission applies whoever the creator is, and graal-api no longer
  # has `create pods` since the Role was aligned with the infrastructure (2026-10-02, lot 2 of graal-wt-c6) —
  # it creates Jobs. Before, the RBAC refusal passed for an "unexpected refusal" (web-live red).
  # 1. privileged pod: must be refused at admission
  if out="$(render psa-privileged-pod.yaml | k create -f - 2>&1)"; then
    k -n graal-run delete pod psa-check-privileged --wait=false >/dev/null 2>&1 || true
    die "PSA: a privileged pod was ADMITTED in graal-run"
  fi
  grep -q 'violates PodSecurity "restricted' <<<"$out" || die "PSA: unexpected refusal of the privileged pod: $out"
  ok "PSA: privileged pod REJECTED in graal-run ($(grep -o 'violates PodSecurity "[^"]*"' <<<"$out"))"

  # 2. restricted pod: must run to completion
  k -n graal-run delete pod psa-check-restricted --ignore-not-found --wait=true >/dev/null
  render psa-restricted-pod.yaml | k create -f - >/dev/null
  if ! k -n graal-run wait --for=jsonpath='{.status.phase}'=Succeeded pod/psa-check-restricted --timeout=180s >/dev/null; then
    k -n graal-run describe pod psa-check-restricted >&2 || true
    die "PSA: the restricted pod did not finish as Succeeded"
  fi
  out="$(k -n graal-run logs psa-check-restricted)"
  grep -q graal-psa-restricted-ok <<<"$out" || die "PSA: unexpected output from the restricted pod: $out"
  if k -n graal-run get pod psa-check-restricted -o jsonpath='{.spec.volumes[*].name}' | grep -q kube-api-access; then
    die "graal-runner: a ServiceAccount token is mounted (automountServiceAccountToken: false expected)"
  fi
  k -n graal-run delete pod psa-check-restricted --wait=false >/dev/null
  ok "PSA: restricted pod (runAsNonRoot, drop ALL, seccomp RuntimeDefault) → Succeeded, without SA token ($(head -1 <<<"$out" | cut -d' ' -f1))"
}

# After a Docker restart, the daemon restarts the k3d containers WITHOUT going through
# `k3d cluster start`: the coredns ConfigMap keeps only the node, and the pods lose
# host.k3d.internal (Keycloak, S3 of the compose stack) and the registry — smoke I8 red, measured on
# 2026-09-28. Both entries are restored if missing, then we wait for a pod to resolve them.
ensure_host_dns() {
  local hosts gw reg node api_ip api_line=""
  hosts="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  # The graal-api container of the loop (dev/api-image.sh) has a fixed IP on k3d-graal: the job pods
  # call it back at `graal-api.k3d.internal` (GRAAL_API_INTERNAL_URL). It is lost too
  # on a Docker restart — it is restored if the container exists.
  api_ip="$(docker inspect "graal-api-local-$(setting GRAAL_API_LOCAL_PORT 8080)" \
    -f "{{with index .NetworkSettings.Networks \"k3d-$K3D_CLUSTER\"}}{{.IPAddress}}{{end}}" 2>/dev/null || true)"
  [ -z "$api_ip" ] || api_line="$api_ip graal-api.k3d.internal"
  if grep -q ' host\.k3d\.internal$' <<<"$hosts" && grep -q " $REGISTRY_NAME\$" <<<"$hosts" \
     && { [ -z "$api_line" ] || grep -qx "$api_line" <<<"$hosts"; }; then
    ok "CoreDNS resolves host.k3d.internal and $REGISTRY_NAME${api_line:+ and graal-api.k3d.internal}"
    return
  fi
  gw="$(host_gateway_ip "k3d-$K3D_CLUSTER")"
  reg="$(docker inspect "$REGISTRY_NAME" -f "{{(index .NetworkSettings.Networks \"k3d-$K3D_CLUSTER\").IPAddress}}")"
  [ -n "$gw" ] && [ -n "$reg" ] || die "gateway ($gw) or registry IP ($reg) not found on the k3d-$K3D_CLUSTER network"
  node="$(grep -v -e ' host\.k3d\.internal$' -e " $REGISTRY_NAME\$" -e ' graal-api\.k3d\.internal$' <<<"$hosts")"
  warn "CoreDNS lost host.k3d.internal / $REGISTRY_NAME / graal-api.k3d.internal (Docker restarted?): reinjecting"
  k -n kube-system patch cm coredns --type merge \
    -p "$(jq -n --arg v "$(printf '%s\n%s host.k3d.internal\n%s %s' "$node" "$gw" "$reg" "$REGISTRY_NAME"; [ -z "$api_line" ] || printf '\n%s' "$api_line")" '{data:{NodeHosts:$v}}')" >/dev/null
  k -n kube-system rollout restart deploy/coredns >/dev/null
  k -n kube-system rollout status deploy/coredns --timeout=180s >/dev/null
  # The kubelet takes up to ~60 s to propagate the ConfigMap (observed: a first attempt right after
  # the restart still fails): we probe from a real pod until it resolves.
  local i out
  for i in $(seq 1 12); do
    out="$(k -n kube-system run "dns-check-$i" --rm -i --restart=Never --quiet --image="$(check_image)" \
      --command -- nslookup host.k3d.internal 2>/dev/null || true)"
    if grep -q "$gw" <<<"$out"; then
      ok "CoreDNS: host.k3d.internal → $gw, $REGISTRY_NAME → $reg (reinjected)"
      return
    fi
    sleep 10
  done
  die "CoreDNS still does not see host.k3d.internal after 120 s"
}

main() {
  ensure_registry
  ensure_cluster
  apply_manifests
  write_sa_kubeconfig
  check_rbac
  push_check_image
  # AFTER push_check_image: the DNS probe runs in a pod that pulls `check_image` from the local
  # registry. On a NEW cluster (CI, R1.4, 2026-09-29), the image was not there yet: 12 probes failing
  # on pull, 14 min, then "CoreDNS still does not see host.k3d.internal" — although
  # nothing was lost. The pull by the node goes through Docker's DNS, not through CoreDNS.
  ensure_host_dns
  check_psa
  printf '%s\n' "${C_GREEN}${C_BOLD}k3d graal OK${C_OFF} — kubectl --context $K3D_CONTEXT … (current context unchanged: $(kubectl config current-context 2>/dev/null || echo none))"
}

main
