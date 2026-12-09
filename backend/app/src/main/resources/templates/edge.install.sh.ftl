<#--
 #%L
 Graal Platform
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0085 §7, lot E4 : le script servi par GET /api/v1/edge/install.sh. SANS AUCUN SECRET : le seul
     geste sensible est le code d'enrôlement, passé par l'opérateur (usage unique, 24 h) et posé dans un
     Secret du k3s depuis un fichier 0600, jamais en argument d'une commande.

     Valeurs de la plateforme posées par `shq` (un mot shell inerte), jamais interprétées :
       api         URL de l'API (EdgeHandler.SAFE_URL) — obligatoire ;
       agentImage  image de l'agent PAR DIGEST (…/edge-agent@sha256:…) — facultative : absente, le
                   script exige --image (aucune image n'est tirée par étiquette) ;
       mqttUrl     URL WSS du broker — facultative (défaut wss://<hôte de l'API>/mqtt), sert au
                   contrôle réseau ; l'agent reçoit la vraie à l'enrôlement ;
       policyRegistries  liste YAML en ligne des registres de la politique locale par défaut : le
                   projet public des runtimes de la plateforme (`["<préfixe>"]`), ou `[]` si la
                   plateforme n'en nomme pas (DP-1, 2026-11-12 ; avant, le registre d'un exploitant).
     Pas de valeur multi-ligne par shq ici : son `$'…'` est du bash, ce script est en sh POSIX.

     Les blocs « >>> <chemin> … <<< <chemin> » COPIENT des fichiers du dépôt (devices/agent/k8s/*.yaml,
     deploy/cosign.pub) : un contrôle de la CI refuse tout écart.
     Tout le script est dans main(), appelée à la DERNIÈRE ligne : un téléchargement tronqué
     (curl | sh) n'exécute rien. -->
#!/bin/sh
# graal edge — installation d'un site (ADR 0085). L'agent tourne dans un pod du k3s local.
#   curl -fsSL <API>/api/v1/edge/install.sh | sudo sh -s -- --code XXXX-XXXX [--name <nom>]
# Seule exigence réseau : une sortie HTTPS (443) vers l'API, proxy accepté (--proxy ou HTTPS_PROXY).
# Rejouable : relancer la même commande répare, met à jour, ou rattrape un enrôlement en échec.
set -eu

GRAAL_API=${shq(api)}
GRAAL_EDGE_IMAGE_DEFAULT=${shq(agentImage!"")}
GRAAL_MQTT_URL=${shq(mqttUrl!"")}
GRAAL_POLICY_REGISTRIES=${shq(policyRegistries!"[]")}
<#noparse>
# ── épinglages (relevés le 2026-10-19 dans les sha256sum-<arch>.txt de la release k3s) ───────────
K3S_VERSION='v1.36.5+k3s1'
K3S_VERSION_URL='v1.36.5%2Bk3s1'
K3S_INSTALL_SH_SHA256='46177d4c99440b4c0311b67233823a8e8a2fc09693f6c89af1a7161e152fbfad'
K3S_RELEASES='https://github.com/k3s-io/k3s/releases/download'
K3S_RAW='https://raw.githubusercontent.com/k3s-io/k3s'

# empreinte épinglée d'un artefact k3s pour l'architecture du boîtier
pinned() {
  case "$1-$ARCH" in
    bin-amd64) echo d73847bcd3c5fccef0115b372e2f9a91f3032dc84bbf71518a4617565294d313 ;;
    bin-arm64) echo 135e34cb9e8a1cfae3cb55577789e93501efe7edc080a8b2630458a85b07721e ;;
    zst-amd64) echo 7d939471907df2d4e537a9c308bf94173e453fff4a2e9e77e9ae92a64be3007f ;;
    zst-arm64) echo aeb7b47b0f0cb1356a5f0bc1c11b7c499deceeeafcd411963064e02bfc77da84 ;;
    gz-amd64) echo 53b76460862db28d81651e5bb1f7d9dbdf32adb25bc35b6db8b1d4c2423efb56 ;;
    gz-arm64) echo 5a1adb9d844283cad8677c27511a128d09e6e29e679962494ae4d71cfedee910 ;;
    *) echo inconnu ;;
  esac
}

# Clé publique cosign des images de graal (signatures cosign v3).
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

# ── sorties ──────────────────────────────────────────────────────────────────────────────────────
say() { printf 'graal edge : %s\n' "$*"; }
ok() { printf 'graal edge : ✓ %s\n' "$*"; }
warn() { printf 'graal edge : ATTENTION — %s\n' "$*" >&2; }
die() { printf 'graal edge : ÉCHEC — %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'USAGE'
usage : install.sh --code XXXX-XXXX [options]        (en root : curl … | sudo sh -s -- --code …)

  --code XXXX-XXXX     code d'enrôlement (console › Appareils › Ajouter un site edge ; 24 h, usage
                       unique). Facultatif pour rejouer l'installation d'un site déjà enrôlé.
  --name <nom>         nom du site dans la console ([A-Za-z0-9 ._-], 63 caractères au plus)
  --image <réf@sha256:…>
                       image de l'agent PAR DIGEST (miroir du client) ; défaut : celle de la plateforme
  --ca-file <pem>      CA d'entreprise (proxy qui intercepte le TLS) : contrôles et agent
  --proxy <url>        proxy de sortie http://[utilisateur:mdp@]hôte:port ; défaut : HTTPS_PROXY
                       (sudo efface l'environnement : préférer --proxy)
  --k3s-airgap <archive.tar[.gz]>
                       site sans internet : archive de k3s v1.36.5+k3s1 avec k3s (ou k3s-arm64),
                       install.sh et k3s-airgap-images-<arch>.tar.zst (empreintes vérifiées), plus,
                       facultatif, edge-agent*.tar (image de l'agent en archive OCI)
  --uninstall          retire l'agent et ses namespaces (graal-edge, graal-run) ; k3s reste en place
  --api <url>          URL de l'API (défaut : celle qui a servi ce script)
  --no-registry-mirror ne pas tirer les images par la plateforme (registre joignable en direct, ou miroir
                       du site déjà décrit dans /etc/rancher/k3s/registries.yaml)
  -h, --help           cette aide

Étapes : contrôles (Linux amd64/arm64, root, horloge, HTTPS vers l'API, disque) ; k3s épinglé s'il
manque ; namespaces graal-edge et graal-run en PSA restricted ; agent par digest ; code dans un
Secret ; politique locale par défaut ; attente de « site en ligne ».
Délais (secondes) : GRAAL_EDGE_PULL_TIMEOUT_S=300, GRAAL_EDGE_WAIT_S=120, GRAAL_EDGE_K3S_TIMEOUT_S=180.
USAGE
}

usage_error() { printf 'graal edge : %s\n\n' "$*" >&2; usage >&2; exit 2; }
need_value() { [ "$1" -ge 2 ] || usage_error "valeur manquante pour $2"; }
matches() { printf '%s' "$1" | grep -Eq "$2"; }
# Un proxy peut porter un mot de passe : il n'est jamais affiché.
masked() { printf '%s' "$1" | sed -E 's#^([a-z]+://)[^@/]*@#\1***@#'; }
host_of() { printf '%s' "$1" | sed -E 's#^[a-z]+://([^/@]*@)?(\[[^]]*\]|[^/:]+).*#\2#'; }

fetch() {
  if [ -n "$CA_BUNDLE" ]; then curl --cacert "$CA_BUNDLE" "$@"; else curl "$@"; fi
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  else openssl dgst -sha256 -r "$1" | cut -d' ' -f1; fi
}

# fichier, clé d'épinglage (ou empreinte), libellé
verify() {
  case "$2" in
    bin|zst|gz) want=$(pinned "$2") ;;
    *) want=$2 ;;
  esac
  [ "$(sha256_of "$1")" = "$want" ] \
    || die "empreinte sha256 de $3 incorrecte : fichier altéré ou mauvaise version (attendu k3s $K3S_VERSION)"
}

# Le code de sortie de curl, en diagnostic nommé.
curl_reason() {
  case "$1" in
    5) echo "PROXY : le nom du proxy $(masked "$PROXY") ne se résout pas" ;;
    6) echo "DNS : $2 ne se résout pas depuis ce boîtier (resolv.conf, DNS du site ?)" ;;
    7) echo "RÉSEAU : connexion impossible vers $2:443 (pare-feu ? proxy obligatoire : --proxy)" ;;
    28) echo "RÉSEAU : délai dépassé vers $2 (pare-feu qui jette les paquets ? proxy obligatoire : --proxy)" ;;
    35|53|54|58|59|66|80|83|90|91) echo "TLS : poignée de main impossible avec $2 (proxy qui intercepte le TLS ? --ca-file)" ;;
    51|60|77) echo "TLS : certificat de $2 non reconnu (proxy qui intercepte le TLS ? fournir sa CA : --ca-file)" ;;
    56) echo "PROXY : tunnel CONNECT refusé vers $2 (identifiants du proxy ? liste blanche ?)" ;;
    *) echo "RÉSEAU : curl a rendu le code $1 vers $2" ;;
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
    [ "$i" -lt "$K3S_TIMEOUT_S" ] || die "k3s ne répond pas après ${K3S_TIMEOUT_S} s (journalctl -u k3s -n 50)"
    sleep 3
  done
  # L'apiserver répond AVANT que le kubelet n'ait enregistré son nœud : `wait --all` sur zéro nœud échoue
  # aussitôt (« no matching resources found »). Mesuré sur un hôte rapide le 2026-10-27 : abandon une
  # seconde avant que le nœud ne soit Ready. On attend donc d'abord qu'un nœud existe.
  while [ -z "$(kctl get nodes -o name 2>/dev/null)" ]; do
    i=$((i + 3))
    [ "$i" -lt "$K3S_TIMEOUT_S" ] || die "aucun nœud k3s enregistré après ${K3S_TIMEOUT_S} s (journalctl -u k3s -n 50)"
    sleep 3
  done
  kctl wait --for=condition=Ready node --all --timeout="${K3S_TIMEOUT_S}s" >/dev/null \
    || die "le nœud k3s n'est pas Ready (k3s kubectl describe node)"
}

# Image de l'agent fournie hors ligne (edge-agent*.tar) : k3s l'importe au démarrage depuis
# agent/images ; un k3s déjà démarré la reçoit par ctr.
stage_agent_images() {
  [ -n "$AIRGAP_DIR" ] || return 0
  for f in "$AIRGAP_DIR"/edge-agent*.tar; do
    [ -f "$f" ] || continue
    mkdir -p /var/lib/rancher/k3s/agent/images
    cp "$f" /var/lib/rancher/k3s/agent/images/
    if k3s_ready; then
      k3s ctr -n k8s.io images import "$f" >/dev/null </dev/null || die "import de $(basename "$f") impossible"
    fi
    ok "image de l'agent importée depuis l'archive ($(basename "$f"))"
  done
}

# k3s déjà là : le proxy doit être dans son environnement pour qu'il tire les images.
ensure_k3s_proxy() {
  [ -n "$PROXY" ] || return 0
  env_file=/etc/systemd/system/k3s.service.env
  [ -f "$env_file" ] || env_file=/etc/rancher/k3s/k3s.env
  if [ ! -f "$env_file" ]; then
    warn "environnement de k3s introuvable : vérifier que k3s tire les images par le proxy"
    return 0
  fi
  grep -q '^HTTPS_PROXY=' "$env_file" && return 0
  { echo "HTTPS_PROXY=$PROXY"; echo "HTTP_PROXY=$PROXY"; echo "NO_PROXY=$NO_PROXY"; } >> "$env_file"
  chmod 0600 "$env_file"
  say "proxy ajouté à $env_file : redémarrage de k3s (les pods continuent de tourner)"
  service_k3s restart
  wait_k3s
}

# Les adresses IPv4 du nœud et son nom, séparés par des virgules (pour NO_PROXY).
node_addresses() {
  { ip -o -4 addr show scope global 2>/dev/null | awk '{ sub(/\/.*/, "", $4); print $4 }' \
      || hostname -I 2>/dev/null | tr ' ' '\n'
    hostname 2>/dev/null
  } | awk 'NF && !seen[$0]++' | paste -sd, -
}

# ── images : le relais de la plateforme ─────────────────────────────────────────────────────────
# Le registre des images de graal n'a pas d'adresse sur Internet (preuve publique, 2026-10-27). La
# plateforme en relaie la partie PUBLIQUE (projet graal-runtime : agent et runtimes) sous /v2/ de son
# API, en lecture seule et par digest (ADR 0099). Détecté, pas supposé : 401 sur /v2/ avec un realm de
# jeton servi par la MÊME origine. Sinon (plateforme sans relais, --no-registry-mirror) : rien n'est écrit.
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

registries_yaml() { # registre, miroir
  printf '%s\n' "# graal-edge : écrit par install.sh (ADR 0099). Supprimer ce fichier pour tirer en direct." \
    'mirrors:' "  \"$1\":" '    endpoint:' "      - \"$2\""
}

# Le registre de la plateforme (celui de l'image par défaut) passe par son relais. 0 : le fichier a
# changé, k3s doit le relire ; 1 : rien à faire. Un registries.yaml du SITE n'est jamais réécrit.
write_registries() {
  [ -n "$REGISTRY_MIRROR" ] || return 1
  registry=${GRAAL_EDGE_IMAGE_DEFAULT%%/*}
  registries_yaml "$registry" "$REGISTRY_MIRROR" > "$T/registries.yaml"
  if [ -f "$K3S_REGISTRIES" ]; then
    cmp -s "$T/registries.yaml" "$K3S_REGISTRIES" && return 1
    if ! head -n 1 "$K3S_REGISTRIES" | grep -q '^# graal-edge'; then
      warn "$K3S_REGISTRIES appartient au site : non modifié. Pour tirer par la plateforme, y décrire le miroir $registry → $REGISTRY_MIRROR"
      return 1
    fi
  fi
  mkdir -p "$(dirname "$K3S_REGISTRIES")"
  cp "$T/registries.yaml" "$K3S_REGISTRIES"
  chmod 0600 "$K3S_REGISTRIES"
  ok "images tirées par la plateforme : $registry → $REGISTRY_MIRROR ($K3S_REGISTRIES)"
}

# Le miroir écrit par graal (et lui seul) est retiré : --no-registry-mirror, --uninstall. 0 : retiré,
# k3s doit relire ; 1 : rien à faire.
remove_registries() {
  [ -f "$K3S_REGISTRIES" ] && head -n 1 "$K3S_REGISTRIES" | grep -q '^# graal-edge' || return 1
  rm -f "$K3S_REGISTRIES"
  ok "miroir de la plateforme retiré ($K3S_REGISTRIES) : k3s tire de nouveau en direct"
}

install_k3s() {
  [ ! -e /etc/kubernetes/admin.conf ] \
    || die "un autre Kubernetes est installé (/etc/kubernetes/admin.conf) : non pris en charge, k3s est requis"
  if [ -n "$AIRGAP_DIR" ]; then
    say "installation de k3s $K3S_VERSION depuis l'archive hors ligne"
    for f in "$K3S_BIN" install.sh; do
      [ -f "$AIRGAP_DIR/$f" ] || die "l'archive hors ligne ne contient pas $f"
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
      die "l'archive hors ligne ne contient pas k3s-airgap-images-$ARCH.tar.zst (ni .tar.gz)"
    fi
    skip=true
  else
    say "installation de k3s $K3S_VERSION (binaire et script officiels, empreintes épinglées)"
    fetch -fsSL --retry 3 --connect-timeout 15 -o "$T/k3s" "$K3S_RELEASES/$K3S_VERSION_URL/$K3S_BIN" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" github.com) — téléchargement de k3s ; site sans internet : --k3s-airgap"
    fetch -fsSL --retry 3 --connect-timeout 15 -o "$T/k3s-install.sh" "$K3S_RAW/$K3S_VERSION_URL/install.sh" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" raw.githubusercontent.com) — script de k3s ; site sans internet : --k3s-airgap"
    # binary : le script officiel garde la main sur la politique SELinux (paquet k3s-selinux).
    skip=binary
  fi
  verify "$T/k3s" bin "$K3S_BIN"
  verify "$T/k3s-install.sh" "$K3S_INSTALL_SH_SHA256" "install.sh de k3s"
  install -m 0755 "$T/k3s" /usr/local/bin/k3s
  stage_agent_images
  # Le script officiel recopie HTTPS_PROXY / HTTP_PROXY / NO_PROXY de l'environnement dans
  # k3s.service.env (0600). traefik retiré : l'agent ne sert rien, le boîtier n'ouvre ni 80 ni 443.
  INSTALL_K3S_SKIP_DOWNLOAD=$skip INSTALL_K3S_VERSION=$K3S_VERSION \
    INSTALL_K3S_EXEC='server --disable=traefik --write-kubeconfig-mode=0600' \
    sh "$T/k3s-install.sh" >"$T/k3s-install.log" 2>&1 </dev/null \
    || { tail -n 20 "$T/k3s-install.log" >&2; die "installation de k3s en échec (journal ci-dessus)"; }
  wait_k3s
  ok "k3s $K3S_VERSION installé et prêt"
}

uninstall() {
  if ! command -v k3s >/dev/null 2>&1; then
    say "k3s absent : rien à retirer."
    return 0
  fi
  say "retrait de l'agent : namespaces $NS_AGENT et $NS_RUN (runs arrêtés, clé du device effacée)"
  kctl delete namespace "$NS_AGENT" "$NS_RUN" --ignore-not-found --wait=true --timeout=180s
  if remove_registries; then
    service_k3s restart || true
  fi
  ok "agent retiré. k3s reste installé (le retirer : /usr/local/bin/k3s-uninstall.sh)."
  say "supprimer aussi le device dans la console (Appareils) : sa clé n'existe plus."
}

# ── manifestes ───────────────────────────────────────────────────────────────────────────────────
# Trois essais : juste après sa création, un namespace reçoit son SA `default` du contrôleur, et
# l'apply qui le pose aussi perd la course (AlreadyExists, mesuré sur k3s v1.36.5).
apply_quoted() {
  cat > "$T/manifeste.yaml"
  for essai in 1 2 3; do
    if kctl apply -f "$T/manifeste.yaml" >/dev/null 2>"$T/apply.err"; then return 0; fi
    [ "$essai" = 3 ] || sleep 2
  done
  cat "$T/apply.err" >&2
  die "kubectl apply refusé ($1)"
}

# objet généré sur l'entrée standard → étiqueté → appliqué
label_apply() {
  kctl label --local -f - app.kubernetes.io/name=graal-edge-agent app.kubernetes.io/part-of=graal -o yaml \
    | kctl apply -f - >/dev/null
}

# Un Secret à une clé, depuis un fichier 0600 : la valeur n'apparaît sur aucune ligne de commande.
put_secret() { # nom, clé, fichier
  kctl -n "$NS_AGENT" delete secret "$1" --ignore-not-found >/dev/null
  kctl -n "$NS_AGENT" create secret generic "$1" --from-file="$2=$3" >/dev/null || die "Secret $1 refusé"
  kctl -n "$NS_AGENT" label secret "$1" app.kubernetes.io/part-of=graal --overwrite >/dev/null
}

apply_namespaces() {
# >>> devices/agent/k8s/namespaces.yaml
apply_quoted namespaces <<'EOF'
# Deux namespaces PSA `restricted` sur le k3s du device (ADR 0085) :
#  - graal-edge : l'agent lui-même ;
#  - graal-run  : les runs (Jobs, Deployments) que l'agent y pose. Même nom et mêmes labels que
#    ../k3s/graal-device-rbac.yaml (mode kubeconfig, ADR 0027) : les deux peuvent coexister.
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
# Le SA `default` de graal-run ne monte pas de jeton : un pod qui ne nomme pas son SA n'a aucun
# accès à l'apiserver du device. Les runs utilisent graal-edge-runner, posé par l'agent (idem).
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
# Les droits de l'agent : un Role dans graal-run, rien de cluster-scoped, aucun Secret.
# Chaque verbe correspond à un appel de graal_edge_agent/k8s.py (KubeBackend) ; rien de plus :
#   create / get+update (409 → replace) / list (suivi, ménage) / delete (annulation, ménage)
# - Jobs : immuables (jamais update), lus par list seulement.
# - Pods : list + watch (statuts), pods/log : get (logs, GRAAL_RUN_RESULTS). Jamais exec ni attach.
# - ServiceAccounts : get + create (le SA sans jeton des runs, posé une fois, jamais modifié).
# La version du k3s (/version) est publique pour tout compte authentifié (system:public-info-viewer).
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
# Clé du device (0600), identité, file locale SQLite : survivent au redémarrage du pod et du k3s.
# local-path (classe par défaut de k3s). Perdre ce volume = ré-enrôler le device.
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

# La copie de devices/agent/k8s/policy.yaml ne nomme aucun registre (`allowed_registries: []`) : on y pose
# ceux de la plateforme (GRAAL_POLICY_REGISTRIES, validés par graal-api), puis on applique.
apply_policy_registries() {
  sed "s|^    allowed_registries: \[\]\$|    allowed_registries: $GRAAL_POLICY_REGISTRIES|" | apply_quoted politique
}

apply_policy() {
# >>> devices/agent/k8s/policy.yaml
apply_policy_registries <<'EOF'
# Politique locale du site : ce que CE boîtier accepte d'exécuter (graal_edge_agent/policy.py).
# Hors politique : ack `rejected`, raison nommée. Sans politique, TOUT run est refusé.
# install.sh la pose UNE fois (absente seulement) : une politique modifiée sur le site survit aux
# réinstallations. La modifier : k3s kubectl -n graal-edge edit configmap graal-edge-policy
# (l'agent relit le fichier quand il change, sans redémarrage).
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
    # Images des runs : celles du projet public des runtimes de la plateforme, par digest (install.sh pose ses
    # registres ; à la main, les nommer ici : une liste vide refuse tout run).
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

# Seul bloc NON cité : ${IMAGE} et ${CONFIG_SHA} y sont remplacés (le fichier source n'a ni $, ni `, ni \).
apply_deployment() {
# >>> devices/agent/k8s/deployment.yaml
apply_quoted agent <<EOF
# L'agent : une seule réplique (un seul écrivain de la base SQLite, un seul client MQTT
# graal-<device_id>), Recreate pour ne jamais avoir deux pods sur le PVC. PSA restricted complet.
# install.sh embarque CE fichier (contrôle de dérive en CI) ;
# il y remplace l'image (par digest) et l'empreinte de la configuration.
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
        # La configuration n'est lue qu'au démarrage : une empreinte qui change relance le pod.
        graal.systems/config-sha256: "${CONFIG_SHA}"
    spec:
      serviceAccountName: graal-edge-agent
      # L'agent parle au k3s local avec SON jeton (Role borné à graal-run) ; les runs, eux, n'en ont pas.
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
            # Code d'enrôlement à usage unique (24 h). Absent : l'agent attend un
            # « graal-edge-agent enroll » ou est déjà enrôlé. install.sh supprime le Secret une
            # fois le site en ligne.
            - name: GRAAL_EDGE_ENROLL_CODE
              valueFrom:
                secretKeyRef:
                  name: graal-edge-enroll
                  key: code
                  optional: true
            # Proxy d'entreprise AVEC identifiants (sinon « proxy: » dans edge-agent.yaml).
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
          # La boucle principale écrit /tmp/graal-edge-agent.heartbeat à chaque passage (aussi en
          # attente d'enrôlement ou de k3s). Pas de sonde de disponibilité : l'agent ne sert rien.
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
        # /etc/graal = edge-agent.yaml (+ ca.pem, mqtt-url) de la configuration, policy.yaml de la
        # politique. Pas de subPath : une politique modifiée arrive dans le pod sans redémarrage.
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

# ── état de l'agent, lu dans le pod (jamais deviné) ─────────────────────────────────────────────
agent_status() {
  kctl -n "$NS_AGENT" exec "deploy/$DEPLOY" -- /opt/venv/bin/graal-edge-agent status </dev/null 2>/dev/null
}
# valeur d'un champ de premier niveau du JSON de `status` (indenté, une clé par ligne)
json_field() {
  sed -n "s/^  \"$1\": \"\{0,1\}\([^\",]*\)\"\{0,1\},\{0,1\}\$/\1/p" | head -n 1
}
pod_field() {
  kctl -n "$NS_AGENT" get pod -l "$SELECTOR" -o jsonpath="{.items[0].$1}" 2>/dev/null || true
}

image_diagnostic() {
  # la cause racine est dans le message d'attente du conteneur et l'événement « Failed to pull » ;
  # les digests sont retirés avant de chercher 401/403 (un hexadécimal peut les contenir)
  {
    pod_field 'status.containerStatuses[0].state.waiting.message'
    echo
    kctl -n "$NS_AGENT" get events --field-selector involvedObject.kind=Pod \
      -o jsonpath='{range .items[*]}{.message}{"\n"}{end}' 2>/dev/null | grep 'Failed to pull' | tail -n 2
  } | sed -E 's/@sha256:[0-9a-f]{64}//g' > "$T/events" || true
  if grep -q -i 'no match for platform' "$T/events"; then
    echo "IMAGE ABSENTE POUR $ARCH : $IMAGE n'a pas de variante $ARCH (no match for platform)"
  elif grep -q -i -E 'pull access denied|authorization failed|unauthorized|401|403' "$T/events"; then
    echo "IMAGE REFUSÉE : le registre refuse le pull anonyme de $IMAGE (projet privé, ou dépôt absent ; miroir : --image)"
  elif grep -q -i -E 'not ?found|manifest unknown' "$T/events"; then
    echo "IMAGE INTROUVABLE : $IMAGE (digest inconnu du registre, ou miroir incomplet : --image)"
  elif grep -q -i -E 'x509|certificate' "$T/events"; then
    echo "TLS : k3s ne reconnaît pas le certificat du registre (CA d'entreprise à ajouter au magasin de l'hôte, puis systemctl restart k3s)"
  elif grep -q -i -E 'proxyconnect|proxy' "$T/events"; then
    echo "PROXY : k3s ne tire pas l'image par le proxy (HTTPS_PROXY dans k3s.service.env ?)"
  elif grep -q -i -E 'no such host|lookup' "$T/events"; then
    echo "DNS : k3s ne résout pas le registre de $IMAGE"
  else
    echo "IMAGE : pull de $IMAGE impossible — $(grep . "$T/events" | tail -n 1 | cut -c1-300)"
  fi
}

agent_diagnostic() {
  kctl -n "$NS_AGENT" logs "deploy/$DEPLOY" --tail=300 > "$T/agent.log" 2>/dev/null || true
  if grep -q -E 'ENROLLMENT_REFUSED|enrôlement refusé' "$T/agent.log"; then
    echo "CODE REFUSÉ : inconnu, expiré ou déjà utilisé — demander un nouveau code (console › Appareils › Ajouter un site edge) et relancer avec --code"
  elif grep -q -i -E 'CERTIFICATE_VERIFY_FAILED|certificate verify failed|SSLCertVerification|SSL:' "$T/agent.log"; then
    echo "TLS : l'agent ne reconnaît pas le certificat de l'API ou du broker (proxy qui intercepte le TLS ? relancer avec --ca-file)"
  elif grep -q -E 'Tunnel connection failed|ProxyError|CONNECT refusé par le proxy|le proxy a fermé' "$T/agent.log"; then
    echo "PROXY : le proxy refuse le tunnel de l'agent (identifiants ? $API_HOST et $MQTT_HOST en liste blanche ?)"
  elif grep -q 'connexion refusée par le broker' "$T/agent.log"; then
    echo "BROKER : connexion MQTT refusée (jeton refusé : horloge du boîtier ? device révoqué dans la console ?)"
  elif grep -q -E 'WebsocketConnectionError|WebSocket handshake' "$T/agent.log"; then
    echo "BROKER : la poignée de main WebSocket vers $GRAAL_MQTT_URL échoue (proxy ou filtrage qui casse l'Upgrade WebSocket ? broker absent de la plateforme ?)"
  elif grep -q -i -E 'Name or service not known|Temporary failure in name resolution|No address associated|getaddrinfo|nodename nor servname' "$T/agent.log"; then
    echo "DNS : le pod ne résout pas $API_HOST (CoreDNS relaie le resolv.conf de l'hôte : k3s kubectl -n kube-system logs deploy/coredns)"
  elif grep -q -i -E 'timed out|Connection refused|Network is unreachable|No route to host' "$T/agent.log"; then
    echo "RÉSEAU : le pod ne joint pas $API_HOST:443 (pare-feu ? proxy obligatoire : --proxy)"
  elif grep -q "en attente d'enrôlement" "$T/agent.log"; then
    echo "ENRÔLEMENT : l'agent attend un code — relancer avec --code XXXX-XXXX"
  else
    echo "l'agent ne s'est pas annoncé — journaux : k3s kubectl -n $NS_AGENT logs deploy/$DEPLOY --tail=50"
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
      *) usage_error "argument inconnu : $1" ;;
    esac
  done

  GRAAL_API=${GRAAL_API%/}
  matches "$GRAAL_API" '^https://[A-Za-z0-9.:_-]+(/[A-Za-z0-9._~/-]*)?$' \
    || usage_error "URL de l'API invalide (https://… attendu)"
  CODE=$(printf '%s' "$CODE" | tr '[:lower:]' '[:upper:]')
  if [ -n "$CODE" ]; then
    matches "$CODE" '^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$' \
      || usage_error "code d'enrôlement invalide : XXXX-XXXX attendu (lettres et chiffres, sans 0, 1, I ni O)"
  fi
  if [ -n "$NAME" ]; then
    matches "$NAME" '^[A-Za-z0-9][A-Za-z0-9 ._-]{0,62}$' \
      || usage_error "nom de site invalide : [A-Za-z0-9 ._-], 63 caractères au plus"
  fi
  [ -n "$IMAGE" ] || IMAGE=$GRAAL_EDGE_IMAGE_DEFAULT
  if [ "$UNINSTALL" = false ]; then
    [ -n "$IMAGE" ] \
      || die "la plateforme ne publie pas d'image d'agent épinglée (graal.edge.agent-image) : passer --image <réf>@sha256:<digest>"
    matches "$IMAGE" '^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$' \
      || usage_error "image invalide : une référence PAR DIGEST est exigée (…@sha256:<64 hex>)"
  fi
  [ -n "$PROXY" ] || PROXY=${HTTPS_PROXY:-${https_proxy:-}}
  if [ -n "$PROXY" ]; then
    matches "$PROXY" '^https?://([^@/[:space:]]+@)?[A-Za-z0-9.-]+(:[0-9]{1,5})?/?$' \
      || usage_error "proxy invalide : http://[utilisateur:mdp@]hôte:port attendu"
    PROXY=${PROXY%/}
  fi
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || usage_error "CA illisible : $CA_FILE"
    grep -q -- '-----BEGIN CERTIFICATE-----' "$CA_FILE" || usage_error "$CA_FILE n'est pas un certificat PEM"
  fi
  [ -z "$AIRGAP" ] || [ -r "$AIRGAP" ] || usage_error "archive hors ligne illisible : $AIRGAP"
  [ -n "$GRAAL_MQTT_URL" ] || GRAAL_MQTT_URL="wss://$(host_of "$GRAAL_API")/mqtt"
  API_HOST=$(host_of "$GRAAL_API")
  MQTT_HOST=$(host_of "$GRAAL_MQTT_URL")

  # ── (a) contrôles du boîtier ───────────────────────────────────────────────────────────────────
  [ "$(uname -s)" = Linux ] || die "Linux est requis (système : $(uname -s))"
  case "$(uname -m)" in
    x86_64|amd64) ARCH=amd64; K3S_BIN=k3s ;;
    aarch64|arm64) ARCH=arm64; K3S_BIN=k3s-arm64 ;;
    *) die "architecture non prise en charge : $(uname -m) (amd64 ou arm64)" ;;
  esac
  [ "$(id -u)" -eq 0 ] || die "à lancer en root : curl -fsSL $GRAAL_API/api/v1/edge/install.sh | sudo sh -s -- --code …"

  if [ "$UNINSTALL" = true ]; then
    uninstall
    return 0
  fi

  command -v curl >/dev/null 2>&1 || die "curl est requis"
  command -v sha256sum >/dev/null 2>&1 || command -v openssl >/dev/null 2>&1 || die "sha256sum (ou openssl) est requis"

  umask 077
  T=$(mktemp -d "${TMPDIR:-/tmp}/graal-edge.XXXXXX") || die "mktemp impossible"
  trap 'rm -rf "$T"' EXIT
  trap 'exit 130' INT TERM

  if [ -n "$PROXY" ]; then
    HTTPS_PROXY=$PROXY https_proxy=$PROXY HTTP_PROXY=$PROXY http_proxy=$PROXY
    export HTTPS_PROXY https_proxy HTTP_PROXY http_proxy
  fi
  # Le k3s local, ses pods, ses services ET LE NŒUD ne passent jamais par le proxy : l'apiserver joint le
  # kubelet par l'adresse du nœud (logs, exec). Sans elle dans NO_PROXY, k3s envoyait ces appels au proxy,
  # qui les refuse (502) : plus aucun log de run ne remontait derrière un proxy (preuve E6, 2026-10-23).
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
    200) ok "sortie HTTPS vers $API_HOST" ;;
    501) die "le mode edge est coupé sur cette plateforme (501 feature_disabled) : voir son administrateur" ;;
    407) die "PROXY : authentification exigée (407) — --proxy http://utilisateur:mdp@hôte:port" ;;
    *) die "l'API répond $http_code sur /api/v1/edge/keys (200 attendu)" ;;
  esac
  if [ "$MQTT_HOST" != "$API_HOST" ]; then
    fetch -sS -o /dev/null --connect-timeout 15 --max-time 30 "https://$MQTT_HOST/" 2>"$T/curl.err" \
      || die "$(curl_reason "$?" "$MQTT_HOST") — hôte du broker MQTT"
    ok "sortie HTTPS vers le broker $MQTT_HOST"
  fi

  server_date=$(sed -n 's/^[Dd]ate:[[:space:]]*//p' "$T/headers" | tr -d '\r' | head -n 1)
  # date -d de GNU, sinon -D de busybox (format de l'en-tête HTTP : Mon, 19 Oct 2026 17:59:30 GMT)
  if [ -n "$server_date" ] && { server_s=$(date -u -d "$server_date" +%s 2>/dev/null) \
       || server_s=$(date -u -D '%a, %d %b %Y %H:%M:%S GMT' -d "$server_date" +%s 2>/dev/null); }; then
    skew=$(($(date -u +%s) - server_s))
    [ "$skew" -ge 0 ] || skew=$((-skew))
    if [ "$skew" -gt 120 ]; then
      warn "l'horloge du boîtier diverge de ${skew} s de celle de l'API (plus de 120 s) : commandes signées et jeton du broker seront refusés. Activer NTP (timedatectl set-ntp true)."
    else
      ok "horloge (écart ${skew} s)"
    fi
  else
    warn "horloge non vérifiée (en-tête Date absent, ou date -d indisponible)"
  fi

  disk_dir=/var/lib
  [ ! -d /var/lib/rancher ] || disk_dir=/var/lib/rancher
  free_kb=$(df -Pk "$disk_dir" | awk 'NR == 2 { print $4 }')
  free_gb=$((free_kb / 1048576))
  [ "$free_kb" -ge 3145728 ] || die "disque : ${free_gb} Gio libres sous $disk_dir (3 Gio au moins : k3s, agent, images des runs)"
  if [ "$free_kb" -lt 10485760 ]; then
    warn "disque : ${free_gb} Gio libres sous $disk_dir — une image de run (python, spark…) pèse 1 à 3 Gio"
  else
    ok "disque (${free_gb} Gio libres)"
  fi
  [ "$ARCH" = amd64 ] || warn "arm64 : l'image de l'agent doit avoir une variante arm64 (sinon « no match for platform »)"

  # ── (b) k3s ────────────────────────────────────────────────────────────────────────────────────
  if [ -n "$AIRGAP" ]; then
    AIRGAP_DIR="$T/airgap"
    mkdir "$AIRGAP_DIR"
    tar -xf "$AIRGAP" -C "$AIRGAP_DIR" </dev/null || die "archive hors ligne illisible : $AIRGAP"
  fi
  detect_registry_mirror
  if command -v k3s >/dev/null 2>&1; then
    if ! k3s_ready; then
      say "k3s présent mais arrêté : démarrage"
      service_k3s start || true
    fi
    wait_k3s
    ok "k3s déjà installé ($(k3s --version 2>/dev/null | head -n 1 | cut -d' ' -f3)) : réutilisé"
    ensure_k3s_proxy
    if write_registries || { [ "$NO_REGISTRY_MIRROR" = true ] && remove_registries; }; then
      say "miroir de registre changé : redémarrage de k3s (les pods continuent de tourner)"
      service_k3s restart
      wait_k3s
    fi
    stage_agent_images
  else
    # Écrit AVANT le premier démarrage : k3s ne lit registries.yaml qu'au démarrage.
    write_registries || true
    install_k3s
  fi

  # Signature : cosign v3 s'il est là ; sinon l'empreinte, venue de l'API en HTTPS, fait foi. Par le
  # relais, cosign ne joint pas le registre (et le relais ne sert que des digests, pas les étiquettes
  # de signature) : pour une image de CE registre, c'est alors l'empreinte qui fait foi.
  if [ -n "$REGISTRY_MIRROR" ] && [ "${IMAGE%%/*}" = "${GRAAL_EDGE_IMAGE_DEFAULT%%/*}" ]; then
    say "signature non vérifiée sur ce boîtier (image tirée par le relais de la plateforme) : l'image est épinglée par digest"
  elif command -v cosign >/dev/null 2>&1 && cosign version 2>/dev/null | grep -q 'GitVersion:[[:space:]]*v3'; then
    printf '%s\n' "$COSIGN_PUB" > "$T/cosign.pub"
    cosign verify --key "$T/cosign.pub" --insecure-ignore-tlog=true "$IMAGE" >/dev/null 2>"$T/cosign.err" </dev/null \
      || die "signature cosign de $IMAGE invalide ou absente (miroir : copier aussi les signatures, cosign copy)"
    ok "signature cosign de l'image vérifiée"
  else
    say "signature non vérifiée sur ce boîtier (cosign v3 absent) : l'image est épinglée par digest"
  fi

  # ── (c) namespaces, droits, volume ─────────────────────────────────────────────────────────────
  apply_namespaces
  apply_rbac
  apply_pvc
  ok "namespaces $NS_AGENT et $NS_RUN (PSA restricted), droits de l'agent, volume d'état"

  # ── (d) configuration, proxy, code d'enrôlement ────────────────────────────────────────────────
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
    || die "ConfigMap graal-edge-agent-config refusée"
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
    ok "site déjà enrôlé ($(json_field device_id < "$T/status.json"))${CODE:+ : le code ne sert pas}"
    kctl -n "$NS_AGENT" delete secret graal-edge-enroll --ignore-not-found >/dev/null
  elif [ -n "$CODE" ]; then
    printf '%s' "$CODE" > "$T/code"
    put_secret graal-edge-enroll code "$T/code"
    rm -f "$T/code"
    ok "code d'enrôlement posé (Secret graal-edge-enroll, effacé dès le site en ligne)"
  else
    die "site pas encore enrôlé : --code XXXX-XXXX est requis (console › Appareils › Ajouter un site edge)"
  fi

  # ── (e) politique locale : posée UNE fois, jamais écrasée (le site peut la durcir) ─────────────
  if kctl -n "$NS_AGENT" get configmap graal-edge-policy >/dev/null 2>&1; then
    ok "politique locale existante conservée (configmap graal-edge-policy)"
  else
    apply_policy
    ok "politique locale par défaut : images $GRAAL_POLICY_REGISTRIES par digest ; 2 CPU, 4 Gio, 24 h par run"
  fi

  # ── l'agent ────────────────────────────────────────────────────────────────────────────────────
  apply_deployment
  # L'agent ne lit le code qu'en démarrant : pas encore enrôlé = on le relance (rattrape un essai
  # précédent en échec, ou un Secret posé après le pod).
  if [ "$enrolled" = false ] && kctl -n "$NS_AGENT" get pod -l "$SELECTOR" -o name 2>/dev/null | grep -q .; then
    kctl -n "$NS_AGENT" rollout restart "deploy/$DEPLOY" >/dev/null
  fi
  ok "agent déployé"

  # ── (f) attente : pod démarré, puis enrôlé et connecté au broker ───────────────────────────────
  say "attente du pod de l'agent (téléchargement de l'image, ${PULL_TIMEOUT_S} s au plus)"
  start_s=$(date +%s)
  i=0
  config_error_since=""
  while [ "$(pod_field status.phase)" != Running ]; do
    reason=$(pod_field 'status.containerStatuses[0].state.waiting.reason')
    # CreateContainerConfigError est souvent PASSAGER (un Secret ou une ConfigMap pas encore visible
    # juste après sa création ; kubelet réessaie seul) : fatal seulement s'il dure 60 s. Avant, le
    # premier relevé arrêtait l'installation, message vide (preuve contre la prod, 2026-10-26).
    if [ "$reason" = CreateContainerConfigError ]; then
      config_error_since=${config_error_since:-$i}
      [ $((i - config_error_since)) -lt 60 ] \
        || die "pod refusé : $(pod_field 'status.containerStatuses[0].state.waiting.message') — k3s kubectl -n $NS_AGENT describe pod -l $SELECTOR"
    else
      config_error_since=""
    fi
    case "$reason" in
      InvalidImageName) die "IMAGE : référence invalide $IMAGE" ;;
      ImagePullBackOff|ErrImagePull)
        diagnostic=$(image_diagnostic)
        case "$diagnostic" in "IMAGE ABSENTE"*|"IMAGE INTROUVABLE"*|"IMAGE REFUSÉE"*) die "$diagnostic" ;; esac ;;
    esac
    i=$((i + 3))
    if [ "$i" -ge "$PULL_TIMEOUT_S" ]; then
      case "$reason" in
        ImagePullBackOff|ErrImagePull|ContainerCreating) die "$(image_diagnostic)" ;;
        *) die "le pod de l'agent n'a pas démarré en ${PULL_TIMEOUT_S} s (état : ${reason:-$(pod_field status.phase)}) — k3s kubectl -n $NS_AGENT describe pod -l $SELECTOR" ;;
      esac
    fi
    sleep 3
  done
  ok "pod de l'agent démarré"

  say "attente de l'enrôlement et de la connexion au broker (${WAIT_S} s au plus)"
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
        # connecté depuis le début de l'installation, ou présence annoncée il y a moins de 150 s
        [ $((connected_ms / 1000)) -lt "$start_s" ] || break
        [ $(($(date +%s) - presence_ms / 1000)) -gt 150 ] || break
      fi
    fi
    restarts=$(pod_field 'status.containerStatuses[0].restartCount')
    [ "${restarts:-0}" -lt 3 ] || die "l'agent redémarre en boucle — $(agent_diagnostic)"
    i=$((i + 3))
    if [ "$i" -ge "$WAIT_S" ]; then
      [ -z "$device_id" ] || die "enrôlé ($device_id) mais pas connecté au broker $GRAAL_MQTT_URL en ${WAIT_S} s — $(agent_diagnostic)"
      die "$(agent_diagnostic)"
    fi
    sleep 3
  done

  # Le code est consommé : il ne reste pas dans le k3s.
  kctl -n "$NS_AGENT" delete secret graal-edge-enroll --ignore-not-found >/dev/null
  ok "site en ligne : $device_id"
  say "il apparaît « en ligne » dans la console (Appareils). État local : k3s kubectl -n $NS_AGENT exec deploy/$DEPLOY -- graal-edge-agent status"
}

main "$@"
</#noparse>
