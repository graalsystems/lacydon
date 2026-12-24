<#--
 #%L
 Graal Platform
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0085 §7, lot E4: the script served by GET /api/v1/edge/install.sh. WITHOUT ANY SECRET: the only
     sensitive step is the enrollment code, passed by the operator (single use, 24 h) and put in a
     k3s Secret from a 0600 file, never as a command argument.

     Platform values set by `shq` (an inert shell word), never interpreted:
       api         API URL (EdgeHandler.SAFE_URL) — mandatory;
       agentImage  agent image BY DIGEST (…/edge-agent@sha256:…) — optional: when absent, the
                   script requires --image (no image is pulled by tag);
       mqttUrl     broker WSS URL — optional (default wss://<API host>/mqtt), used for the
                   network check; the agent receives the real one at enrollment;
       policyRegistries  inline YAML list of the registries of the default local policy: the
                   public project of the platform's runtimes (`["<prefix>"]`), or `[]` if the
                   platform names none (DP-1, 2026-11-12; before, an operator's registry).
     No multi-line value through shq here: its `$'…'` is bash, this script is POSIX sh.

     The ">>> <path> … <<< <path>" blocks COPY files from the repository (devices/agent/k8s/*.yaml,
     deploy/cosign.pub): a CI check refuses any deviation.
     The whole script is in main(), called on the LAST line: a truncated download
     (curl | sh) executes nothing. -->
#!/bin/sh
# graal edge — installation of a site (ADR 0085). The agent runs in a pod of the local k3s.
#   curl -fsSL <API>/api/v1/edge/install.sh | sudo sh -s -- --code XXXX-XXXX [--name <name>]
# Only network requirement: HTTPS egress (443) to the API, proxy accepted (--proxy or HTTPS_PROXY).
# Replayable: running the same command again repairs, upgrades, or catches up on a failed enrollment.
set -eu

GRAAL_API=${shq(api)}
GRAAL_EDGE_IMAGE_DEFAULT=${shq(agentImage!"")}
GRAAL_MQTT_URL=${shq(mqttUrl!"")}
GRAAL_POLICY_REGISTRIES=${shq(policyRegistries!"[]")}
<#noparse>
# ── pins (recorded on 2026-10-19 from the sha256sum-<arch>.txt of the k3s release) ───────────────
K3S_VERSION='v1.36.5+k3s1'
K3S_VERSION_URL='v1.36.5%2Bk3s1'
K3S_INSTALL_SH_SHA256='46177d4c99440b4c0311b67233823a8e8a2fc09693f6c89af1a7161e152fbfad'
K3S_RELEASES='https://github.com/k3s-io/k3s/releases/download'
K3S_RAW='https://raw.githubusercontent.com/k3s-io/k3s'

# pinned digest of a k3s artifact for the box's architecture
pinned() {
  case "$1-$ARCH" in
    bin-amd64) echo d73847bcd3c5fccef0115b372e2f9a91f3032dc84bbf71518a4617565294d313 ;;
    bin-arm64) echo 135e34cb9e8a1cfae3cb55577789e93501efe7edc080a8b2630458a85b07721e ;;
    zst-amd64) echo 7d939471907df2d4e537a9c308bf94173e453fff4a2e9e77e9ae92a64be3007f ;;
    zst-arm64) echo aeb7b47b0f0cb1356a5f0bc1c11b7c499deceeeafcd411963064e02bfc77da84 ;;
    gz-amd64) echo 53b76460862db28d81651e5bb1f7d9dbdf32adb25bc35b6db8b1d4c2423efb56 ;;
    gz-arm64) echo 5a1adb9d844283cad8677c27511a128d09e6e29e679962494ae4d71cfedee910 ;;
    *) echo unknown ;;
  esac
}

# cosign public key of graal's images (cosign v3 signatures).
# >>> deploy/cosign.pub
COSIGN_PUB='-----BEGIN PUBLIC KEY-----
MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEL+yW4EYwrBk2O/gMNe3b1Knrtr2k
OycdrIcmyxJQajbRxNZNPfcvNaZBDQfOOpVTSBmM/+aUHawTsWT3Zcyk/w==
-----END PUBLIC KEY-----'
# <<< deploy/cosign.pub

NS_AGENT=graal-edge
NS_RUN=graal-run
DEPLOY=graal-edge-agent
SELECTOR=app.kubernetes.io/name=graal-edge-agent
PULL_TIMEOUT_S=${GRAAL_EDGE_PULL_TIMEOUT_S:-300}
WAIT_S=${GRAAL_EDGE_WAIT_S:-120}
K3S_TIMEOUT_S=${GRAAL_EDGE_K3S_TIMEOUT_S:-180}
K3S_REGISTRIES=${GRAAL_EDGE_K3S_REGISTRIES:-/etc/rancher/k3s/registries.yaml}

CODE=""
NAME=""
IMAGE=""
CA_FILE=""
PROXY=""
AIRGAP=""
AIRGAP_DIR=""
UNINSTALL=false
REGISTRY_MIRROR=""
NO_REGISTRY_MIRROR=false
T=""

# ── outputs ──────────────────────────────────────────────────────────────────────────────────────
say() { printf 'graal edge : %s\n' "$*"; }
ok() { printf 'graal edge : ✓ %s\n' "$*"; }
warn() { printf 'graal edge : ATTENTION — %s\n' "$*" >&2; }
die() { printf 'graal edge: FAILURE — %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'USAGE'
usage : install.sh --code XXXX-XXXX [options]        (en root : curl … | sudo sh -s -- --code …)

  --code XXXX-XXXX     enrollment code (console › Devices › Add an edge site; 24 h, single
                       use). Optional to replay the installation of an already enrolled site.
  --name <name>        name of the site in the console ([A-Za-z0-9 ._-], 63 characters at most)
  --image <ref@sha256:…>
                       agent image BY DIGEST (customer mirror); default: the platform's
  --ca-file <pem>      corporate CA (proxy that intercepts TLS): checks and agent
  --proxy <url>        egress proxy http://[user:password@]host:port; default: HTTPS_PROXY
                       (sudo clears the environment: prefer --proxy)
  --k3s-airgap <archive.tar[.gz]>
                       site without internet: k3s archive v1.36.5+k3s1 with k3s (or k3s-arm64),
                       install.sh and k3s-airgap-images-<arch>.tar.zst (digests verified), plus,
                       optional, edge-agent*.tar (agent image as an OCI archive)
  --uninstall          removes the agent and its namespaces (graal-edge, graal-run); k3s stays in place
  --api <url>          API URL (default: the one that served this script)
  --no-registry-mirror do not pull images through the platform (registry reachable directly, or site
                       mirror already described in /etc/rancher/k3s/registries.yaml)
  -h, --help           this help

Steps: checks (Linux amd64/arm64, root, clock, HTTPS to the API, disk); pinned k3s if
missing; namespaces graal-edge and graal-run in PSA restricted; agent by digest; code in a
Secret; default local policy; wait for "site online".
Timeouts (seconds): GRAAL_EDGE_PULL_TIMEOUT_S=300, GRAAL_EDGE_WAIT_S=120, GRAAL_EDGE_K3S_TIMEOUT_S=180.
USAGE
}

usage_error() { printf 'graal edge : %s\n\n' "$*" >&2; usage >&2; exit 2; }
need_value() { [ "$1" -ge 2 ] || usage_error "missing value for $2"; }
matches() { printf '%s' "$1" | grep -Eq "$2"; }
# A proxy may carry a password: it is never displayed.
masked() { printf '%s' "$1" | sed -E 's#^([a-z]+://)[^@/]*@#\1***@#'; }
host_of() { printf '%s' "$1" | sed -E 's#^[a-z]+://([^/@]*@)?(\[[^]]*\]|[^/:]+).*#\2#'; }

fetch() {
  if [ -n "$CA_BUNDLE" ]; then curl --cacert "$CA_BUNDLE" "$@"; else curl "$@"; fi
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  else openssl dgst -sha256 -r "$1" | cut -d' ' -f1; fi
}

# file, pin key (or digest), label
verify() {
  case "$2" in
    bin|zst|gz) want=$(pinned "$2") ;;
    *) want=$2 ;;
  esac
  [ "$(sha256_of "$1")" = "$want" ] \
    || die "incorrect sha256 digest of $3: file altered or wrong version (expected k3s $K3S_VERSION)"
}

# curl's exit code, as an explicit diagnosis.
curl_reason() {
  case "$1" in
    5) echo "PROXY: the proxy name $(masked "$PROXY") does not resolve" ;;
    6) echo "DNS: $2 does not resolve from this box (resolv.conf, site DNS?)" ;;
    7) echo "NETWORK: cannot connect to $2:443 (firewall? mandatory proxy: --proxy)" ;;
    28) echo "NETWORK: timeout towards $2 (firewall dropping packets? mandatory proxy: --proxy)" ;;
    35|53|54|58|59|66|80|83|90|91) echo "TLS: handshake impossible with $2 (proxy intercepting TLS? --ca-file)" ;;
    51|60|77) echo "TLS: certificate of $2 not recognized (proxy intercepting TLS? provide its CA: --ca-file)" ;;
    56) echo "PROXY: CONNECT tunnel refused to $2 (proxy credentials? allowlist?)" ;;
    *) echo "NETWORK: curl returned code $1 to $2" ;;
  esac
}

# ── k3s ──────────────────────────────────────────────────────────────────────────────────────────
kctl() { k3s kubectl "$@"; }
k3s_ready() { k3s kubectl get --raw=/readyz >/dev/null 2>&1; }
service_k3s() { # start | restart
  if command -v systemctl >/dev/null 2>&1; then systemctl "$1" k3s </dev/null; else rc-service k3s "$1" </dev/null; fi
}

wait_k3s() {
  i=0
  while ! k3s_ready; do
    i=$((i + 3))
    [ "$i" -lt "$K3S_TIMEOUT_S" ] || die "k3s does not respond after ${K3S_TIMEOUT_S} s (journalctl -u k3s -n 50)"
    sleep 3
  done
  # The apiserver answers BEFORE the kubelet has registered its node: `wait --all` on zero nodes fails
  # at once ("no matching resources found"). Measured on a fast host on 2026-10-27: gave up one
  # second before the node was Ready. So we first wait for a node to exist.
  while [ -z "$(kctl get nodes -o name 2>/dev/null)" ]; do
    i=$((i + 3))
    [ "$i" -lt "$K3S_TIMEOUT_S" ] || die "no k3s node registered after ${K3S_TIMEOUT_S} s (journalctl -u k3s -n 50)"
    sleep 3
  done
  kctl wait --for=condition=Ready node --all --timeout="${K3S_TIMEOUT_S}s" >/dev/null \
    || die "the k3s node is not Ready (k3s kubectl describe node)"
}

# Agent image provided offline (edge-agent*.tar): k3s imports it at start-up from
# agent/images; an already started k3s receives it through ctr.
stage_agent_images() {
  [ -n "$AIRGAP_DIR" ] || return 0
  for f in "$AIRGAP_DIR"/edge-agent*.tar; do
    [ -f "$f" ] || continue
    mkdir -p /var/lib/rancher/k3s/agent/images
    cp "$f" /var/lib/rancher/k3s/agent/images/
    if k3s_ready; then
      k3s ctr -n k8s.io images import "$f" >/dev/null </dev/null || die "import de $(basename "$f") impossible"
    fi
    ok "agent image imported from the archive ($(basename "$f"))"
  done
}

# k3s already there: the proxy must be in its environment for it to pull images.
ensure_k3s_proxy() {
  [ -n "$PROXY" ] || return 0
  env_file=/etc/systemd/system/k3s.service.env
  [ -f "$env_file" ] || env_file=/etc/rancher/k3s/k3s.env
  if [ ! -f "$env_file" ]; then
    warn "k3s environment not found: check that k3s pulls images through the proxy"
    return 0
  fi
  grep -q '^HTTPS_PROXY=' "$env_file" && return 0
  { echo "HTTPS_PROXY=$PROXY"; echo "HTTP_PROXY=$PROXY"; echo "NO_PROXY=$NO_PROXY"; } >> "$env_file"
  chmod 0600 "$env_file"
  say "proxy added to $env_file: restarting k3s (pods keep running)"
  service_k3s restart
  wait_k3s
}

# The node's IPv4 addresses and its name, comma-separated (for NO_PROXY).
node_addresses() {
  { ip -o -4 addr show scope global 2>/dev/null | awk '{ sub(/\/.*/, "", $4); print $4 }' \
      || hostname -I 2>/dev/null | tr ' ' '\n'
    hostname 2>/dev/null
  } | awk 'NF && !seen[$0]++' | paste -sd, -
}

# ── images: the platform's relay ────────────────────────────────────────────────────────────────
# The registry of graal's images has no address on the Internet (public proof, 2026-10-27). The
# platform relays its PUBLIC part (graal-runtime project: agent and runtimes) under /v2/ of its
# API, read-only and by digest (ADR 0099). Detected, not assumed: 401 on /v2/ with a token realm
# served by the SAME origin. Otherwise (platform without relay, --no-registry-mirror): nothing is written.
detect_registry_mirror() {
  REGISTRY_MIRROR=""
  [ "$NO_REGISTRY_MIRROR" = false ] && [ -n "${GRAAL_EDGE_IMAGE_DEFAULT%%/*}" ] || return 0
  origin=$(printf '%s' "$GRAAL_API" | sed -E 's#^(https://[^/]+).*#\1#')
  code=$(fetch -sS -o /dev/null -D "$T/v2.headers" -w '%{http_code}' --connect-timeout 15 --max-time 30 \
    "$origin/v2/" 2>/dev/null) || code=000
  if [ "$code" = 401 ] && tr -d '\r' < "$T/v2.headers" | grep -i '^www-authenticate:' \
       | grep -qF "realm=\"$origin/v2/_token\""; then
    REGISTRY_MIRROR=$origin
  else
    REGISTRY_MIRROR=""
  fi
}

registries_yaml() { # registry, mirror
  printf '%s\n' "# graal-edge: written by install.sh (ADR 0099). Delete this file to pull directly." \
    'mirrors:' "  \"$1\":" '    endpoint:' "      - \"$2\""
}

# The platform's registry (that of the default image) goes through its relay. 0: the file has
# changed, k3s must reread it; 1: nothing to do. A registries.yaml of the SITE is never rewritten.
write_registries() {
  [ -n "$REGISTRY_MIRROR" ] || return 1
  registry=${GRAAL_EDGE_IMAGE_DEFAULT%%/*}
  registries_yaml "$registry" "$REGISTRY_MIRROR" > "$T/registries.yaml"
  if [ -f "$K3S_REGISTRIES" ]; then
    cmp -s "$T/registries.yaml" "$K3S_REGISTRIES" && return 1
    if ! head -n 1 "$K3S_REGISTRIES" | grep -q '^# graal-edge'; then
      warn "$K3S_REGISTRIES belongs to the site: not modified. To pull through the platform, describe the mirror $registry → $REGISTRY_MIRROR in it"
      return 1
    fi
  fi
  mkdir -p "$(dirname "$K3S_REGISTRIES")"
  cp "$T/registries.yaml" "$K3S_REGISTRIES"
  chmod 0600 "$K3S_REGISTRIES"
  ok "images pulled through the platform: $registry → $REGISTRY_MIRROR ($K3S_REGISTRIES)"
}

# The mirror written by graal (and it alone) is removed: --no-registry-mirror, --uninstall. 0: removed,
# k3s must reread; 1: nothing to do.
remove_registries() {
  [ -f "$K3S_REGISTRIES" ] && head -n 1 "$K3S_REGISTRIES" | grep -q '^# graal-edge' || return 1
  rm -f "$K3S_REGISTRIES"
  ok "platform mirror removed ($K3S_REGISTRIES): k3s pulls directly again"
}

install_k3s() {
  [ ! -e /etc/kubernetes/admin.conf ] \
    || die "another Kubernetes is installed (/etc/kubernetes/admin.conf): not supported, k3s is required"
  if [ -n "$AIRGAP_DIR" ]; then
    say "installing k3s $K3S_VERSION from the offline archive"
    for f in "$K3S_BIN" install.sh; do
      [ -f "$AIRGAP_DIR/$f" ] || die "the offline archive does not contain $f"
    done
    cp "$AIRGAP_DIR/$K3S_BIN" "$T/k3s"
    cp "$AIRGAP_DIR/install.sh" "$T/k3s-install.sh"
    mkdir -p /var/lib/rancher/k3s/agent/images
    images="$AIRGAP_DIR/k3s-airgap-images-$ARCH.tar"
    if [ -f "$images.zst" ]; then
      verify "$images.zst" zst "k3s-airgap-images-$ARCH.tar.zst"
      cp "$images.zst" /var/lib/rancher/k3s/agent/images/
    elif [ -f "$images.gz" ]; then
      verify "$images.gz" gz "k3s-airgap-images-$ARCH.tar.gz"
      cp "$images.gz" /var/lib/rancher/k3s/agent/images/
    else
      die "the offline archive does not contain k3s-airgap-images-$ARCH.tar.zst (nor .tar.gz)"
    fi
    skip=true
  else
    say "installing k3s $K3S_VERSION (official binary and script, pinned digests)"
    fetch -fsSL --retry 3 --connect-timeout 15 -o "$T/k3s" "$K3S_RELEASES/$K3S_VERSION_URL/$K3S_BIN" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" github.com) — downloading k3s; site without internet: --k3s-airgap"
    fetch -fsSL --retry 3 --connect-timeout 15 -o "$T/k3s-install.sh" "$K3S_RAW/$K3S_VERSION_URL/install.sh" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" raw.githubusercontent.com) — k3s script; site without internet: --k3s-airgap"
    # binary: the official script keeps control of the SELinux policy (k3s-selinux package).
    skip=binary
  fi
  verify "$T/k3s" bin "$K3S_BIN"
  verify "$T/k3s-install.sh" "$K3S_INSTALL_SH_SHA256" "install.sh de k3s"
  install -m 0755 "$T/k3s" /usr/local/bin/k3s
  stage_agent_images
  # The official script copies HTTPS_PROXY / HTTP_PROXY / NO_PROXY from the environment into
  # k3s.service.env (0600). traefik removed: the agent serves nothing, the box opens neither 80 nor 443.
  INSTALL_K3S_SKIP_DOWNLOAD=$skip INSTALL_K3S_VERSION=$K3S_VERSION \
    INSTALL_K3S_EXEC='server --disable=traefik --write-kubeconfig-mode=0600' \
    sh "$T/k3s-install.sh" >"$T/k3s-install.log" 2>&1 </dev/null \
    || { tail -n 20 "$T/k3s-install.log" >&2; die "k3s installation failed (log above)"; }
  wait_k3s
  ok "k3s $K3S_VERSION installed and ready"
}

uninstall() {
  if ! command -v k3s >/dev/null 2>&1; then
    say "k3s absent: nothing to remove."
    return 0
  fi
  say "removing the agent: namespaces $NS_AGENT and $NS_RUN (runs stopped, device key erased)"
  kctl delete namespace "$NS_AGENT" "$NS_RUN" --ignore-not-found --wait=true --timeout=180s
  if remove_registries; then
    service_k3s restart || true
  fi
  ok "agent removed. k3s stays installed (to remove it: /usr/local/bin/k3s-uninstall.sh)."
  say "also delete the device in the console (Devices): its key no longer exists."
}

# ── manifests ────────────────────────────────────────────────────────────────────────────────────
# Three attempts: just after its creation, a namespace receives its `default` SA from the controller, and
# the apply that also sets it loses the race (AlreadyExists, measured on k3s v1.36.5).
apply_quoted() {
  cat > "$T/manifest.yaml"
  for trial in 1 2 3; do
    if kctl apply -f "$T/manifest.yaml" >/dev/null 2>"$T/apply.err"; then return 0; fi
    [ "$trial" = 3 ] || sleep 2
  done
  cat "$T/apply.err" >&2
  die "kubectl apply refused ($1)"
}

# object generated on standard input → labeled → applied
label_apply() {
  kctl label --local -f - app.kubernetes.io/name=graal-edge-agent app.kubernetes.io/part-of=graal -o yaml \
    | kctl apply -f - >/dev/null
}

# A single-key Secret, from a 0600 file: the value appears on no command line.
put_secret() { # name, key, file
  kctl -n "$NS_AGENT" delete secret "$1" --ignore-not-found >/dev/null
  kctl -n "$NS_AGENT" create secret generic "$1" --from-file="$2=$3" >/dev/null || die "Secret $1 refused"
  kctl -n "$NS_AGENT" label secret "$1" app.kubernetes.io/part-of=graal --overwrite >/dev/null
}

apply_namespaces() {
# >>> devices/agent/k8s/namespaces.yaml
apply_quoted namespaces <<'EOF'
# Two PSA `restricted` namespaces on the device's k3s (ADR 0085):
#  - graal-edge: the agent itself;
#  - graal-run : the runs (Jobs, Deployments) that the agent puts there. Same name and same labels as
#    ../k3s/graal-device-rbac.yaml (kubeconfig mode, ADR 0027): both can coexist.
apiVersion: v1
kind: Namespace
metadata:
  name: graal-edge
  labels:
    app.kubernetes.io/part-of: graal
    pod-security.kubernetes.io/enforce: restricted
    pod-security.kubernetes.io/enforce-version: latest
    pod-security.kubernetes.io/audit: restricted
    pod-security.kubernetes.io/warn: restricted
---
apiVersion: v1
kind: Namespace
metadata:
  name: graal-run
  labels:
    app.kubernetes.io/part-of: graal
    pod-security.kubernetes.io/enforce: restricted
    pod-security.kubernetes.io/enforce-version: latest
    pod-security.kubernetes.io/audit: restricted
    pod-security.kubernetes.io/warn: restricted
---
# The `default` SA of graal-run does not mount a token: a pod that does not name its SA has no
# access to the device's apiserver. Runs use graal-edge-runner, set by the agent (likewise).
apiVersion: v1
kind: ServiceAccount
metadata:
  name: default
  namespace: graal-run
automountServiceAccountToken: false
EOF
# <<< devices/agent/k8s/namespaces.yaml
}

apply_rbac() {
# >>> devices/agent/k8s/rbac.yaml
apply_quoted rbac <<'EOF'
# The agent's permissions: a Role in graal-run, nothing cluster-scoped, no Secret.
# Each verb matches a call of graal_edge_agent/k8s.py (KubeBackend); nothing more:
#   create / get+update (409 → replace) / list (tracking, cleanup) / delete (cancellation, cleanup)
# - Jobs: immutable (never update), read through list only.
# - Pods: list + watch (statuses), pods/log: get (logs, GRAAL_RUN_RESULTS). Never exec or attach.
# - ServiceAccounts: get + create (the token-less SA of runs, set once, never modified).
# The k3s version (/version) is public for any authenticated account (system:public-info-viewer).
apiVersion: v1
kind: ServiceAccount
metadata:
  name: graal-edge-agent
  namespace: graal-edge
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: graal-edge-agent
  namespace: graal-run
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
rules:
  - apiGroups: [""]
    resources: ["configmaps", "services"]
    verbs: ["get", "list", "create", "update", "delete"]
  - apiGroups: [""]
    resources: ["serviceaccounts"]
    verbs: ["get", "create"]
  - apiGroups: [""]
    resources: ["pods"]
    verbs: ["list", "watch"]
  - apiGroups: [""]
    resources: ["pods/log"]
    verbs: ["get"]
  - apiGroups: ["batch"]
    resources: ["jobs"]
    verbs: ["list", "create", "delete"]
  - apiGroups: ["apps"]
    resources: ["deployments"]
    verbs: ["get", "list", "create", "update", "delete"]
  - apiGroups: ["networking.k8s.io"]
    resources: ["networkpolicies"]
    verbs: ["get", "list", "create", "update", "delete"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: graal-edge-agent
  namespace: graal-run
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: graal-edge-agent
subjects:
  - kind: ServiceAccount
    name: graal-edge-agent
    namespace: graal-edge
EOF
# <<< devices/agent/k8s/rbac.yaml
}

apply_pvc() {
# >>> devices/agent/k8s/pvc.yaml
apply_quoted pvc <<'EOF'
# Device key (0600), identity, local SQLite queue: they survive a restart of the pod and of k3s.
# local-path (k3s default class). Losing this volume = enrolling the device again.
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: graal-edge-state
  namespace: graal-edge
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
spec:
  accessModes: ["ReadWriteOnce"]
  resources:
    requests:
      storage: 1Gi
EOF
# <<< devices/agent/k8s/pvc.yaml
}

# The copy of devices/agent/k8s/policy.yaml names no registry (`allowed_registries: []`): we put the platform's
# in it (GRAAL_POLICY_REGISTRIES, validated by graal-api), then apply.
apply_policy_registries() {
  sed "s|^    allowed_registries: \[\]\$|    allowed_registries: $GRAAL_POLICY_REGISTRIES|" | apply_quoted policy
}

apply_policy() {
# >>> devices/agent/k8s/policy.yaml
apply_policy_registries <<'EOF'
# The site's local policy: what THIS box agrees to execute (graal_edge_agent/policy.py).
# Outside the policy: `rejected` ack, explicit reason. Without a policy, EVERY run is refused.
# install.sh sets it ONCE (only if absent): a policy modified on the site survives
# reinstallations. To modify it: k3s kubectl -n graal-edge edit configmap graal-edge-policy
# (the agent rereads the file when it changes, without restarting).
apiVersion: v1
kind: ConfigMap
metadata:
  name: graal-edge-policy
  namespace: graal-edge
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
data:
  policy.yaml: |
    # Run images: those of the public project of the platform's runtimes, by digest (install.sh sets its
    # registries; by hand, name them here: an empty list refuses every run).
    allowed_registries: []
    allowed_types: [python, docker, bash, notebook]
    require_digest: true
    max_cpu: "2"
    max_memory: 4Gi
    max_timeout_s: 86400
    default_cpu: 500m
    default_memory: 512Mi
    default_timeout_s: 3600
    run_as_user: 10001
    service_ingress_cidrs: []
EOF
# <<< devices/agent/k8s/policy.yaml
}

# Only UNQUOTED block: ${IMAGE} and ${CONFIG_SHA} are replaced in it (the source file has no $, ` or \).
apply_deployment() {
# >>> devices/agent/k8s/deployment.yaml
apply_quoted agent <<EOF
# The agent: a single replica (a single writer of the SQLite database, a single MQTT client
# graal-<device_id>), Recreate so as never to have two pods on the PVC. Full PSA restricted.
# install.sh embeds THIS file (drift check in CI);
# it replaces in it the image (by digest) and the configuration fingerprint.
apiVersion: apps/v1
kind: Deployment
metadata:
  name: graal-edge-agent
  namespace: graal-edge
  labels:
    app.kubernetes.io/name: graal-edge-agent
    app.kubernetes.io/part-of: graal
spec:
  replicas: 1
  strategy:
    type: Recreate
  selector:
    matchLabels:
      app.kubernetes.io/name: graal-edge-agent
  template:
    metadata:
      labels:
        app.kubernetes.io/name: graal-edge-agent
        app.kubernetes.io/part-of: graal
      annotations:
        # The configuration is only read at start-up: a changing fingerprint restarts the pod.
        graal.systems/config-sha256: "${CONFIG_SHA}"
    spec:
      serviceAccountName: graal-edge-agent
      # The agent talks to the local k3s with ITS token (Role bounded to graal-run); runs have none.
      automountServiceAccountToken: true
      enableServiceLinks: false
      terminationGracePeriodSeconds: 30
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        runAsGroup: 10001
        fsGroup: 10001
        fsGroupChangePolicy: OnRootMismatch
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: agent
          image: ${IMAGE}
          imagePullPolicy: IfNotPresent
          args: ["run"]
          env:
            - name: GRAAL_EDGE_CONFIG
              value: /etc/graal/edge-agent.yaml
            # Single-use enrollment code (24 h). Absent: the agent waits for a
            # "graal-edge-agent enroll" or is already enrolled. install.sh deletes the Secret once
            # the site is online.
            - name: GRAAL_EDGE_ENROLL_CODE
              valueFrom:
                secretKeyRef:
                  name: graal-edge-enroll
                  key: code
                  optional: true
            # Corporate proxy WITH credentials (otherwise "proxy:" in edge-agent.yaml).
            - name: GRAAL_EDGE_PROXY
              valueFrom:
                secretKeyRef:
                  name: graal-edge-proxy
                  key: proxy
                  optional: true
          resources:
            requests:
              cpu: 50m
              memory: 128Mi
            limits:
              cpu: 500m
              memory: 384Mi
          securityContext:
            runAsNonRoot: true
            runAsUser: 10001
            allowPrivilegeEscalation: false
            privileged: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: ["ALL"]
            seccompProfile:
              type: RuntimeDefault
          # The main loop writes /tmp/graal-edge-agent.heartbeat at each pass (also while
          # waiting for enrollment or for k3s). No readiness probe: the agent serves nothing.
          livenessProbe:
            exec:
              command: ["/opt/venv/bin/graal-edge-agent", "health"]
            initialDelaySeconds: 60
            periodSeconds: 60
            timeoutSeconds: 20
            failureThreshold: 3
          volumeMounts:
            - name: state
              mountPath: /var/lib/graal-edge
            - name: config
              mountPath: /etc/graal
              readOnly: true
            - name: tmp
              mountPath: /tmp
      volumes:
        - name: state
          persistentVolumeClaim:
            claimName: graal-edge-state
        # /etc/graal = edge-agent.yaml (+ ca.pem, mqtt-url) from the configuration, policy.yaml from the
        # policy. No subPath: a modified policy reaches the pod without restarting.
        - name: config
          projected:
            defaultMode: 0444
            sources:
              - configMap:
                  name: graal-edge-agent-config
              - configMap:
                  name: graal-edge-policy
        - name: tmp
          emptyDir:
            sizeLimit: 64Mi
EOF
# <<< devices/agent/k8s/deployment.yaml
}

# ── agent state, read in the pod (never guessed) ────────────────────────────────────────────────
agent_status() {
  kctl -n "$NS_AGENT" exec "deploy/$DEPLOY" -- /opt/venv/bin/graal-edge-agent status </dev/null 2>/dev/null
}
# value of a top-level field of the `status` JSON (indented, one key per line)
json_field() {
  sed -n "s/^  \"$1\": \"\{0,1\}\([^\",]*\)\"\{0,1\},\{0,1\}\$/\1/p" | head -n 1
}
pod_field() {
  kctl -n "$NS_AGENT" get pod -l "$SELECTOR" -o jsonpath="{.items[0].$1}" 2>/dev/null || true
}

image_diagnostic() {
  # the root cause is in the container's waiting message and the "Failed to pull" event;
  # digests are removed before looking for 401/403 (a hexadecimal may contain them)
  {
    pod_field 'status.containerStatuses[0].state.waiting.message'
    echo
    kctl -n "$NS_AGENT" get events --field-selector involvedObject.kind=Pod \
      -o jsonpath='{range .items[*]}{.message}{"\n"}{end}' 2>/dev/null | grep 'Failed to pull' | tail -n 2
  } | sed -E 's/@sha256:[0-9a-f]{64}//g' > "$T/events" || true
  if grep -q -i 'no match for platform' "$T/events"; then
    echo "IMAGE MISSING FOR $ARCH: $IMAGE has no $ARCH variant (no match for platform)"
  elif grep -q -i -E 'pull access denied|authorization failed|unauthorized|401|403' "$T/events"; then
    echo "IMAGE REFUSED: the registry refuses the anonymous pull of $IMAGE (private project, or repository absent; mirror: --image)"
  elif grep -q -i -E 'not ?found|manifest unknown' "$T/events"; then
    echo "IMAGE MISSING: $IMAGE (digest unknown to the registry, or incomplete mirror: --image)"
  elif grep -q -i -E 'x509|certificate' "$T/events"; then
    echo "TLS: k3s does not recognize the registry certificate (corporate CA to add to the host store, then systemctl restart k3s)"
  elif grep -q -i -E 'proxyconnect|proxy' "$T/events"; then
    echo "PROXY: k3s does not pull the image through the proxy (HTTPS_PROXY in k3s.service.env?)"
  elif grep -q -i -E 'no such host|lookup' "$T/events"; then
    echo "DNS: k3s does not resolve the registry of $IMAGE"
  else
    echo "IMAGE : pull de $IMAGE impossible — $(grep . "$T/events" | tail -n 1 | cut -c1-300)"
  fi
}

agent_diagnostic() {
  kctl -n "$NS_AGENT" logs "deploy/$DEPLOY" --tail=300 > "$T/agent.log" 2>/dev/null || true
  if grep -q -E 'ENROLLMENT_REFUSED|enrollment refused' "$T/agent.log"; then
    echo "CODE REFUSED: unknown, expired or already used — request a new code (console › Devices › Add an edge site) and rerun with --code"
  elif grep -q -i -E 'CERTIFICATE_VERIFY_FAILED|certificate verify failed|SSLCertVerification|SSL:' "$T/agent.log"; then
    echo "TLS: the agent does not recognize the API or broker certificate (proxy intercepting TLS? rerun with --ca-file)"
  elif grep -q -E 'Tunnel connection failed|ProxyError|CONNECT refused by the proxy|the proxy closed' "$T/agent.log"; then
    echo "PROXY: the proxy refuses the agent's tunnel (credentials? $API_HOST and $MQTT_HOST allowlisted?)"
  elif grep -q 'connection refused by the broker' "$T/agent.log"; then
    echo "BROKER: MQTT connection refused (token refused: box clock? device revoked in the console?)"
  elif grep -q -E 'WebsocketConnectionError|WebSocket handshake' "$T/agent.log"; then
    echo "BROKER: the WebSocket handshake with $GRAAL_MQTT_URL fails (proxy or filtering breaking the WebSocket Upgrade? broker absent from the platform?)"
  elif grep -q -i -E 'Name or service not known|Temporary failure in name resolution|No address associated|getaddrinfo|nodename nor servname' "$T/agent.log"; then
    echo "DNS: the pod does not resolve $API_HOST (CoreDNS forwards the host's resolv.conf: k3s kubectl -n kube-system logs deploy/coredns)"
  elif grep -q -i -E 'timed out|Connection refused|Network is unreachable|No route to host' "$T/agent.log"; then
    echo "NETWORK: the pod does not reach $API_HOST:443 (firewall? mandatory proxy: --proxy)"
  elif grep -q "waiting for enrollment" "$T/agent.log"; then
    echo "ENROLLMENT: the agent is waiting for a code — rerun with --code XXXX-XXXX"
  else
    echo "the agent has not reported in — logs: k3s kubectl -n $NS_AGENT logs deploy/$DEPLOY --tail=50"
  fi
}

# ═════════════════════════════════════════════════════════════════════════════════════════════════
main() {
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --code) need_value "$#" "$1"; CODE=$2; shift 2 ;;
      --code=*) CODE=${1#--code=}; shift ;;
      --name) need_value "$#" "$1"; NAME=$2; shift 2 ;;
      --name=*) NAME=${1#--name=}; shift ;;
      --image) need_value "$#" "$1"; IMAGE=$2; shift 2 ;;
      --image=*) IMAGE=${1#--image=}; shift ;;
      --ca-file) need_value "$#" "$1"; CA_FILE=$2; shift 2 ;;
      --ca-file=*) CA_FILE=${1#--ca-file=}; shift ;;
      --proxy) need_value "$#" "$1"; PROXY=$2; shift 2 ;;
      --proxy=*) PROXY=${1#--proxy=}; shift ;;
      --k3s-airgap) need_value "$#" "$1"; AIRGAP=$2; shift 2 ;;
      --k3s-airgap=*) AIRGAP=${1#--k3s-airgap=}; shift ;;
      --api) need_value "$#" "$1"; GRAAL_API=$2; shift 2 ;;
      --api=*) GRAAL_API=${1#--api=}; shift ;;
      --uninstall) UNINSTALL=true; shift ;;
      --no-registry-mirror) NO_REGISTRY_MIRROR=true; shift ;;
      -h|--help) usage; exit 0 ;;
      *) usage_error "argument unknown : $1" ;;
    esac
  done

  GRAAL_API=${GRAAL_API%/}
  matches "$GRAAL_API" '^https://[A-Za-z0-9.:_-]+(/[A-Za-z0-9._~/-]*)?$' \
    || usage_error "invalid API URL (https://… expected)"
  CODE=$(printf '%s' "$CODE" | tr '[:lower:]' '[:upper:]')
  if [ -n "$CODE" ]; then
    matches "$CODE" '^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$' \
      || usage_error "invalid enrollment code: XXXX-XXXX expected (letters and digits, without 0, 1, I or O)"
  fi
  if [ -n "$NAME" ]; then
    matches "$NAME" '^[A-Za-z0-9][A-Za-z0-9 ._-]{0,62}$' \
      || usage_error "invalid site name: [A-Za-z0-9 ._-], 63 characters at most"
  fi
  [ -n "$IMAGE" ] || IMAGE=$GRAAL_EDGE_IMAGE_DEFAULT
  if [ "$UNINSTALL" = false ]; then
    [ -n "$IMAGE" ] \
      || die "the platform does not publish a pinned agent image (graal.edge.agent-image): pass --image <ref>@sha256:<digest>"
    matches "$IMAGE" '^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$' \
      || usage_error "invalid image: a reference BY DIGEST is required (…@sha256:<64 hex>)"
  fi
  [ -n "$PROXY" ] || PROXY=${HTTPS_PROXY:-${https_proxy:-}}
  if [ -n "$PROXY" ]; then
    matches "$PROXY" '^https?://([^@/[:space:]]+@)?[A-Za-z0-9.-]+(:[0-9]{1,5})?/?$' \
      || usage_error "invalid proxy: http://[user:password@]host:port expected"
    PROXY=${PROXY%/}
  fi
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || usage_error "CA unreadable : $CA_FILE"
    grep -q -- '-----BEGIN CERTIFICATE-----' "$CA_FILE" || usage_error "$CA_FILE is not a PEM certificate"
  fi
  [ -z "$AIRGAP" ] || [ -r "$AIRGAP" ] || usage_error "offline archive unreadable: $AIRGAP"
  [ -n "$GRAAL_MQTT_URL" ] || GRAAL_MQTT_URL="wss://$(host_of "$GRAAL_API")/mqtt"
  API_HOST=$(host_of "$GRAAL_API")
  MQTT_HOST=$(host_of "$GRAAL_MQTT_URL")

  # ── (a) box checks ─────────────────────────────────────────────────────────────────────────────
  [ "$(uname -s)" = Linux ] || die "Linux is required (system: $(uname -s))"
  case "$(uname -m)" in
    x86_64|amd64) ARCH=amd64; K3S_BIN=k3s ;;
    aarch64|arm64) ARCH=arm64; K3S_BIN=k3s-arm64 ;;
    *) die "unsupported architecture: $(uname -m) (amd64 or arm64)" ;;
  esac
  [ "$(id -u)" -eq 0 ] || die "to be run as root: curl -fsSL $GRAAL_API/api/v1/edge/install.sh | sudo sh -s -- --code …"

  if [ "$UNINSTALL" = true ]; then
    uninstall
    return 0
  fi

  command -v curl >/dev/null 2>&1 || die "curl is required"
  command -v sha256sum >/dev/null 2>&1 || command -v openssl >/dev/null 2>&1 || die "sha256sum (or openssl) is required"

  umask 077
  T=$(mktemp -d "${TMPDIR:-/tmp}/graal-edge.XXXXXX") || die "mktemp impossible"
  trap 'rm -rf "$T"' EXIT
  trap 'exit 130' INT TERM

  if [ -n "$PROXY" ]; then
    HTTPS_PROXY=$PROXY https_proxy=$PROXY HTTP_PROXY=$PROXY http_proxy=$PROXY
    export HTTPS_PROXY https_proxy HTTP_PROXY http_proxy
  fi
  # The local k3s, its pods, its services AND THE NODE never go through the proxy: the apiserver reaches the
  # kubelet by the node's address (logs, exec). Without it in NO_PROXY, k3s sent these calls to the proxy,
  # which refuses them (502): no run log came back any more behind a proxy (proof E6, 2026-10-23).
  node_ips=$(node_addresses)
  NO_PROXY="127.0.0.1,localhost,::1,10.42.0.0/16,10.43.0.0/16,.svc,.cluster.local${node_ips:+,$node_ips}${NO_PROXY:+,$NO_PROXY}"
  no_proxy=$NO_PROXY
  export NO_PROXY no_proxy

  CA_BUNDLE=""
  if [ -n "$CA_FILE" ]; then
    CA_BUNDLE="$T/ca-bundle.pem"
    : > "$CA_BUNDLE"
    for b in /etc/ssl/certs/ca-certificates.crt /etc/pki/tls/certs/ca-bundle.crt /etc/ssl/ca-bundle.pem /etc/ssl/cert.pem; do
      if [ -r "$b" ]; then cat "$b" > "$CA_BUNDLE"; break; fi
    done
    cat "$CA_FILE" >> "$CA_BUNDLE"
  fi

  say "API $GRAAL_API — image $IMAGE"
  [ -z "$PROXY" ] || say "proxy $(masked "$PROXY")"

  http_code=$(fetch -sS -o /dev/null -D "$T/headers" -w '%{http_code}' --connect-timeout 15 --max-time 30 \
    "$GRAAL_API/api/v1/edge/keys" 2>"$T/curl.err") || die "$(curl_reason "$?" "$API_HOST")"
  case "$http_code" in
    200) ok "HTTPS egress to $API_HOST" ;;
    501) die "edge mode is turned off on this platform (501 feature_disabled): see its administrator" ;;
    407) die "PROXY: authentication required (407) — --proxy http://user:password@host:port" ;;
    *) die "the API answers $http_code on /api/v1/edge/keys (200 expected)" ;;
  esac
  if [ "$MQTT_HOST" != "$API_HOST" ]; then
    fetch -sS -o /dev/null --connect-timeout 15 --max-time 30 "https://$MQTT_HOST/" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" "$MQTT_HOST") — MQTT broker host"
    ok "HTTPS egress to broker $MQTT_HOST"
  fi

  server_date=$(sed -n 's/^[Dd]ate:[[:space:]]*//p' "$T/headers" | tr -d '\r' | head -n 1)
  # GNU date -d, otherwise busybox -D (HTTP header format: Mon, 19 Oct 2026 17:59:30 GMT)
  if [ -n "$server_date" ] && { server_s=$(date -u -d "$server_date" +%s 2>/dev/null) \
       || server_s=$(date -u -D '%a, %d %b %Y %H:%M:%S GMT' -d "$server_date" +%s 2>/dev/null); }; then
    skew=$(($(date -u +%s) - server_s))
    [ "$skew" -ge 0 ] || skew=$((-skew))
    if [ "$skew" -gt 120 ]; then
      warn "the box clock differs by ${skew} s from the API's (more than 120 s): signed commands and broker token will be refused. Enable NTP (timedatectl set-ntp true)."
    else
      ok "clock (offset ${skew} s)"
    fi
  else
    warn "clock not checked (Date header absent, or date -d unavailable)"
  fi

  disk_dir=/var/lib
  [ ! -d /var/lib/rancher ] || disk_dir=/var/lib/rancher
  free_kb=$(df -Pk "$disk_dir" | awk 'NR == 2 { print $4 }')
  free_gb=$((free_kb / 1048576))
  [ "$free_kb" -ge 3145728 ] || die "disk: ${free_gb} GiB free under $disk_dir (3 GiB at least: k3s, agent, run images)"
  if [ "$free_kb" -lt 10485760 ]; then
    warn "disk: ${free_gb} GiB free under $disk_dir — a run image (python, spark…) weighs 1 to 3 GiB"
  else
    ok "disk (${free_gb} GiB free)"
  fi
  [ "$ARCH" = amd64 ] || warn "arm64: the agent image must have an arm64 variant (otherwise \"no match for platform\")"

  # ── (b) k3s ────────────────────────────────────────────────────────────────────────────────────
  if [ -n "$AIRGAP" ]; then
    AIRGAP_DIR="$T/airgap"
    mkdir "$AIRGAP_DIR"
    tar -xf "$AIRGAP" -C "$AIRGAP_DIR" </dev/null || die "offline archive unreadable: $AIRGAP"
  fi
  detect_registry_mirror
  if command -v k3s >/dev/null 2>&1; then
    if ! k3s_ready; then
      say "k3s present but stopped: starting it"
      service_k3s start || true
    fi
    wait_k3s
    ok "k3s already installed ($(k3s --version 2>/dev/null | head -n 1 | cut -d' ' -f3)): reused"
    ensure_k3s_proxy
    if write_registries || { [ "$NO_REGISTRY_MIRROR" = true ] && remove_registries; }; then
      say "registry mirror changed: restarting k3s (pods keep running)"
      service_k3s restart
      wait_k3s
    fi
    stage_agent_images
  else
    # Written BEFORE the first start: k3s only reads registries.yaml at start-up.
    write_registries || true
    install_k3s
  fi

  # Signature: cosign v3 if it is there; otherwise the digest, received from the API over HTTPS, is authoritative.
  # Through the relay, cosign does not reach the registry (and the relay only serves digests, not the signature
  # tags): for an image of THIS registry, the digest is then authoritative.
  if [ -n "$REGISTRY_MIRROR" ] && [ "${IMAGE%%/*}" = "${GRAAL_EDGE_IMAGE_DEFAULT%%/*}" ]; then
    say "signature not verified on this box (image pulled through the platform relay): the image is pinned by digest"
  elif command -v cosign >/dev/null 2>&1 && cosign version 2>/dev/null | grep -q 'GitVersion:[[:space:]]*v3'; then
    printf '%s\n' "$COSIGN_PUB" > "$T/cosign.pub"
    cosign verify --key "$T/cosign.pub" --insecure-ignore-tlog=true "$IMAGE" >/dev/null 2>"$T/cosign.err" </dev/null \
      || die "cosign signature of $IMAGE invalid or absent (mirror: also copy the signatures, cosign copy)"
    ok "cosign signature of the image verified"
  else
    say "signature not verified on this box (cosign v3 absent): the image is pinned by digest"
  fi

  # ── (c) namespaces, rights, volume ─────────────────────────────────────────────────────────────
  apply_namespaces
  apply_rbac
  apply_pvc
  ok "namespaces $NS_AGENT and $NS_RUN (PSA restricted), agent permissions, state volume"

  # ── (d) configuration, proxy, enrollment code ──────────────────────────────────────────────────
  proxy_secret=false
  case "$PROXY" in *@*) proxy_secret=true ;; esac
  {
    echo "api_url: \"$GRAAL_API\""
    echo "state_dir: /var/lib/graal-edge"
    echo "policy_file: /etc/graal/policy.yaml"
    echo "run_namespace: graal-run"
    echo "runner_service_account: graal-edge-runner"
    [ -z "$NAME" ] || echo "device_name: \"$NAME\""
    [ -z "$PROXY" ] || [ "$proxy_secret" = true ] || echo "proxy: \"$PROXY\""
    [ -z "$CA_FILE" ] || echo "ca_file: /etc/graal/ca.pem"
  } > "$T/edge-agent.yaml"
  printf '%s\n' "$GRAAL_MQTT_URL" > "$T/mqtt-url"
  cat "$T/edge-agent.yaml" "$T/mqtt-url" > "$T/config.all"
  if [ -n "$CA_FILE" ]; then
    cp "$CA_FILE" "$T/ca.pem"
    cat "$T/ca.pem" >> "$T/config.all"
    set -- --from-file=ca.pem="$T/ca.pem"
  else
    set --
  fi
  kctl -n "$NS_AGENT" create configmap graal-edge-agent-config --from-file=edge-agent.yaml="$T/edge-agent.yaml" \
    --from-file=mqtt-url="$T/mqtt-url" "$@" --dry-run=client -o yaml | label_apply \
    || die "ConfigMap graal-edge-agent-config refused"
  if [ "$proxy_secret" = true ]; then
    printf '%s' "$PROXY" > "$T/proxy"
    put_secret graal-edge-proxy proxy "$T/proxy"
    echo "proxy-secret $(sha256_of "$T/proxy")" >> "$T/config.all"
  else
    kctl -n "$NS_AGENT" delete secret graal-edge-proxy --ignore-not-found >/dev/null
  fi
  CONFIG_SHA=$(sha256_of "$T/config.all")
  extras=""
  [ -z "$PROXY" ] || extras="$extras, proxy"
  [ -z "$CA_FILE" ] || extras="$extras, CA du site"
  ok "configuration de l'agent (API, broker $MQTT_HOST$extras)"

  enrolled=false
  if kctl -n "$NS_AGENT" get deploy "$DEPLOY" >/dev/null 2>&1 && agent_status > "$T/status.json" \
     && [ "$(json_field enrolled < "$T/status.json")" = true ]; then
    enrolled=true
  fi
  if [ "$enrolled" = true ]; then
    ok "site already enrolled ($(json_field device_id < "$T/status.json"))${CODE:+: the code is not used}"
    kctl -n "$NS_AGENT" delete secret graal-edge-enroll --ignore-not-found >/dev/null
  elif [ -n "$CODE" ]; then
    printf '%s' "$CODE" > "$T/code"
    put_secret graal-edge-enroll code "$T/code"
    rm -f "$T/code"
    ok "enrollment code set (Secret graal-edge-enroll, erased as soon as the site is online)"
  else
    die "site not enrolled yet: --code XXXX-XXXX is required (console › Devices › Add an edge site)"
  fi

  # ── (e) local policy: set ONCE, never overwritten (the site may tighten it) ────────────────────
  if kctl -n "$NS_AGENT" get configmap graal-edge-policy >/dev/null 2>&1; then
    ok "existing local policy kept (configmap graal-edge-policy)"
  else
    apply_policy
    ok "default local policy: images $GRAAL_POLICY_REGISTRIES by digest; 2 CPU, 4 GiB, 24 h per run"
  fi

  # ── l'agent ────────────────────────────────────────────────────────────────────────────────────
  apply_deployment
  # The agent only reads the code when starting: not enrolled yet = we restart it (catches up on a previous
  # failed attempt, or a Secret set after the pod).
  if [ "$enrolled" = false ] && kctl -n "$NS_AGENT" get pod -l "$SELECTOR" -o name 2>/dev/null | grep -q .; then
    kctl -n "$NS_AGENT" rollout restart "deploy/$DEPLOY" >/dev/null
  fi
  ok "agent deployed"

  # ── (f) wait: pod started, then enrolled and connected to the broker ────────────────────────────
  say "waiting for the agent pod (image download, ${PULL_TIMEOUT_S} s at most)"
  start_s=$(date +%s)
  i=0
  config_error_since=""
  while [ "$(pod_field status.phase)" != Running ]; do
    reason=$(pod_field 'status.containerStatuses[0].state.waiting.reason')
    # CreateContainerConfigError is often TRANSIENT (a Secret or a ConfigMap not yet visible
    # just after its creation; kubelet retries on its own): fatal only if it lasts 60 s. Before, the
    # first reading stopped the installation, with an empty message (proof against prod, 2026-10-26).
    if [ "$reason" = CreateContainerConfigError ]; then
      config_error_since=${config_error_since:-$i}
      [ $((i - config_error_since)) -lt 60 ] \
        || die "pod refused: $(pod_field 'status.containerStatuses[0].state.waiting.message') — k3s kubectl -n $NS_AGENT describe pod -l $SELECTOR"
    else
      config_error_since=""
    fi
    case "$reason" in
      InvalidImageName) die "IMAGE: invalid reference $IMAGE" ;;
      ImagePullBackOff|ErrImagePull)
        diagnostic=$(image_diagnostic)
        case "$diagnostic" in "IMAGE MISSING"*|"IMAGE REFUSED"*) die "$diagnostic" ;; esac ;;
    esac
    i=$((i + 3))
    if [ "$i" -ge "$PULL_TIMEOUT_S" ]; then
      case "$reason" in
        ImagePullBackOff|ErrImagePull|ContainerCreating) die "$(image_diagnostic)" ;;
        *) die "the agent pod did not start within ${PULL_TIMEOUT_S} s (state: ${reason:-$(pod_field status.phase)}) — k3s kubectl -n $NS_AGENT describe pod -l $SELECTOR" ;;
      esac
    fi
    sleep 3
  done
  ok "agent pod started"

  say "waiting for enrollment and connection to the broker (${WAIT_S} s at most)"
  i=0
  device_id=""
  while :; do
    if agent_status > "$T/status.json"; then
      device_id=$(json_field device_id < "$T/status.json")
      mqtt_url=$(json_field mqtt_url < "$T/status.json")
      [ -z "$mqtt_url" ] || GRAAL_MQTT_URL=$mqtt_url
      connected_ms=$(json_field last_connected_ms < "$T/status.json")
      presence_ms=$(json_field last_presence_ms < "$T/status.json")
      case "$connected_ms" in ''|*[!0-9]*) connected_ms=0 ;; esac
      case "$presence_ms" in ''|*[!0-9]*) presence_ms=0 ;; esac
      if [ -n "$device_id" ]; then
        # connected since the start of the installation, or presence announced less than 150 s ago
        [ $((connected_ms / 1000)) -lt "$start_s" ] || break
        [ $(($(date +%s) - presence_ms / 1000)) -gt 150 ] || break
      fi
    fi
    restarts=$(pod_field 'status.containerStatuses[0].restartCount')
    [ "${restarts:-0}" -lt 3 ] || die "the agent restarts in a loop — $(agent_diagnostic)"
    i=$((i + 3))
    if [ "$i" -ge "$WAIT_S" ]; then
      [ -z "$device_id" ] || die "enrolled ($device_id) but not connected to broker $GRAAL_MQTT_URL within ${WAIT_S} s — $(agent_diagnostic)"
      die "$(agent_diagnostic)"
    fi
    sleep 3
  done

  # The code is consumed: it does not stay in k3s.
  kctl -n "$NS_AGENT" delete secret graal-edge-enroll --ignore-not-found >/dev/null
  ok "site online: $device_id"
  say "it appears \"online\" in the console (Devices). Local state: k3s kubectl -n $NS_AGENT exec deploy/$DEPLOY -- graal-edge-agent status"
}

main "$@"
</#noparse>
