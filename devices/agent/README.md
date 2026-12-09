# Agent d'enrôlement d'un device graal

Un *device* est une appliance qui fait tourner son propre k3s, jointe par la plateforme par un
tunnel WireGuard, avec Akri pour ses périphériques USB. graal y lance des runs comme sur une
infrastructure. Décision, menaces et exigences : [ADR 0027](../../docs/adr/0027-les-devices-refonctionnent-enrolement-public-borne-et-signe.md).

| Fichier | Rôle |
|---|---|
| `graal-device-agent.sh` | l'agent, POSIX sh (dash, busybox, bash). `run` = enrôle si besoin, renouvelle le jeton du kubeconfig, repose la cible |
| `graal-device-agent.service` | l'unité systemd (oneshot au démarrage, réessaie toutes les 30 s en cas d'échec) |
| `graal-device-agent.timer` | relance quotidienne : le jeton du kubeconfig dure 30 jours et `run` le renouvelle |
| `device-agent.env.example` | modèle de `/etc/graal/device-agent.env` (aucun secret) |
| `k3s/graal-device-rbac.yaml` | ce que le k3s du device doit porter : `graal-run` en PSA restricted, SA `graal-runner`, SA `graal/graal-api` + Role `graal-scheduler` borné à `graal-run`. **Jamais cluster-admin** |

Porté de `team/client/itx/usb/2-startup-script/2-register.sh` (legacy), sans ses identifiants
Loki/MinIO, sans `set -x` ni `curl -vvv`, sans le jeton d'amorçage lié à `cluster-admin`, et avec la
signature v2 : la signature du legacy (sur `"<id>\n"`, rejouable) est refusée par graal-api.

## Le cycle

1. **Plateforme** : un utilisateur crée un enrôlement (console, Administration › Appareils, ou
   `POST /api/v1/enrollments`). La réponse porte `device_certificate` : un PKCS#12 en base64
   (alias `device`, mot de passe vide), valable 7 jours (`graal.devices.enrollment.ttl`), **à usage
   unique**. C'est un droit d'enrôlement : il se transporte comme un secret.
2. **Device** : `base64 -d > /etc/graal/device.p12`, puis l'agent :
   - `POST /api/v1/devices` (route publique, corps ≤ 64 Kio) avec ce PKCS#12 ;
   - range la clé privée rendue **une seule fois** dans `/var/lib/graal-device/device.key` (0600) ;
   - fabrique le kubeconfig du SA `graal/graal-api` (jeton 30 jours, renouvelé chaque jour par le timer ; serveur = adresse WireGuard **en IP littérale** — un nom d'hôte est refusé — qui doit être dans `graal.devices.allowed-apiserver-cidrs` de la plateforme) ;
   - `PATCH /api/v1/devices/{id}` **signé** : nom, `target` (mode `kubeconfig`), types d'instance.
3. **Plateforme** : un run avec `device_id` part sur le cluster du device.

## Requête signée (format `GRAAL-DEVICE-V2`)

```
Authorization: GRAAL-HMAC-SHA256 <base64(ECDSA-P256-SHA256(chaîne))>
X-Tenant: <locataire>          X-Graal-Date: <secondes Unix>
X-Graal-Nonce: <16-128 [A-Za-z0-9_-]>   X-Graal-Content-SHA256: <sha256 hex du corps>   (PATCH)

chaîne = "GRAAL-DEVICE-V2\n<MÉTHODE>\n<chemin>\n<X-Tenant>\n<date>\n<nonce>\n<sha256 du corps>"
```

Fenêtre de ±5 min (horloge NTP obligatoire), nonce à usage unique. `GRAAL_API` est une **origine**
sans chemin : le chemin signé doit être celui que graal-api reçoit (`/api/v1/devices/<id>`).

## Installer sur une appliance

```bash
# sur le device, en root ; prérequis : k3s, wg-quick@wg0 actif, curl openssl jq
k3s kubectl apply -f k3s/graal-device-rbac.yaml
install -m 0755 graal-device-agent.sh /usr/local/bin/graal-device-agent.sh
install -m 0644 graal-device-agent.service /etc/systemd/system/graal-device-agent.service
install -d -m 0700 /etc/graal
install -m 0600 device-agent.env.example /etc/graal/device-agent.env   # puis l'éditer : GRAAL_API, GRAAL_DEVICE_APISERVER
printf '%s' "$DEVICE_CERTIFICATE_B64" | base64 -d > /etc/graal/device.p12 && chmod 0600 /etc/graal/device.p12
install -m 0644 graal-device-agent.timer /etc/systemd/system/graal-device-agent.timer
systemctl daemon-reload && systemctl enable --now graal-device-agent.service graal-device-agent.timer
journalctl -u graal-device-agent.service -n 20      # « device enrôlé : <id> » puis « cible posée »
/usr/local/bin/graal-device-agent.sh status          # GET signé : 200 et la fiche du device
```

## Essayer sans appliance

`dev/devices/simulate.sh [http://localhost:8080]` joue tout le cycle sur la boucle locale, le
cluster k3d tenant lieu de device (voir `dev/CLAUDE.md`).

## Pièges

- **OpenSSL 3 et BouncyCastle** : un PKCS#12 exporté par `openssl pkcs12 -export` sans `-legacy`
  (AES/PBKDF2, mot de passe vide) est illisible par graal-api, et sans `-caname device` un
  certificat seul n'a pas d'alias. Utiliser le PKCS#12 rendu par la plateforme, tel quel.
- Le PEM de la clé privée arrive sur une ligne : l'agent le replie à 64 colonnes.
- Un device enrôlé n'a pas de propriétaire (il n'avait pas de jeton) : il est visible des
  administrateurs du locataire.

## Mode `agent` : l'agent Python `graal_edge_agent` (ADR 0085)

Le chemin par défaut depuis l'[ADR 0085](../../docs/adr/0085-edge-evenementiel-mqtt.md) : le device
**sort** en WSS 443 vers le broker MQTT 5 de la plateforme, reçoit des commandes **signées**, les
vérifie, applique sa politique locale et pose lui-même ses Jobs dans `graal-run`. La plateforme ne
détient aucun identifiant du k3s. Contrat suivi à la lettre : [`devices/protocole-v1.md`](../protocole-v1.md).
Les fichiers shell ci-dessus servent le mode `kubeconfig` (ADR 0027) et n'en dépendent pas.

| Chemin | Rôle |
|---|---|
| `graal_edge_agent/keys.py` | clé P-256 (0600), CSR, `kid`, enveloppe signée (§3), jeton broker (§5) |
| `graal_edge_agent/enroll.py` | `POST /api/v1/edge/enroll` (code + CSR), identité, trousseau de la plateforme (`GET /api/v1/edge/keys`) |
| `graal_edge_agent/mqtt.py` | lien MQTT 5 (WSS, `clean_start=false`, session 7 j, QoS 1, Will signé, jeton renouvelé, proxy `CONNECT`) |
| `graal_edge_agent/commands.py` | `run` / `cancel` / `desired` : signature, adressage, `not_after`, idempotence `id` + `run_id`, `generation` |
| `graal_edge_agent/policy.py` | `/etc/graal/policy.yaml` : registres, types, plafonds ; **absent = rien n'est autorisé** |
| `graal_edge_agent/k8s.py` | `EdgeRunSpec` → ConfigMap (`/graal` en RO) + Job ou Deployment/Service + NetworkPolicy, PSA restricted |
| `graal_edge_agent/tracker.py`, `logship.py` | statuts `run`, logs par lots (`seq`, 10 000 lignes, gzip+base64 > 4 Kio), `GRAAL_RUN_RESULTS`, ménage |
| `graal_edge_agent/store.py` | SQLite sur PVC : file d'envoi (ack/run > presence > log), ids vus, runs, `generation_applied` |
| `Dockerfile.edge-agent` | image non-root (10001), sans shell, base `ARG BASE` épinglée par digest (harbor) |
| `k8s/` | `graal-edge` + `graal-run` (PSA restricted), SA + Role borné à `graal-run`, configuration, politique, PVC, Deployment — embarqués tels quels par `install.sh` |

### Installer un site : une commande (lot E4)

```bash
curl -fsSL https://<api>/api/v1/edge/install.sh | sudo sh -s -- --code XXXX-XXXX --name atelier-lyon-1
```

Le code vient de la console (Appareils › Ajouter un site edge ; 24 h, usage unique). Le script,
servi par graal-api depuis `backend/app/src/main/resources/templates/edge.install.sh.ftl`, est en sh
POSIX (dash, busybox), en root, rejouable, et n'affiche aucun secret. L'agent tourne **dans un pod
du k3s local**, jamais sur l'hôte ; rien n'est installé par pip.

| Étape | Ce qu'il fait | Échec nommé |
|---|---|---|
| a. contrôles | Linux amd64/arm64, root, sortie HTTPS vers l'API (`/api/v1/edge/keys`, proxy compris), horloge (avertit au-delà de 120 s d'écart avec l'en-tête `Date` de l'API), disque (3 Gio minimum, avertit sous 10) | DNS, PROXY, TLS, RÉSEAU, mode edge coupé (501) |
| b. k3s | absent : **v1.36.5+k3s1**, binaire et `install.sh` officiels vérifiés par sha256 épinglés ; proxy recopié dans `k3s.service.env` ; traefik retiré. Présent : réutilisé (proxy ajouté à son environnement s'il manque) | empreinte incorrecte, k3s pas prêt |
| c. manifestes | `graal-edge` et `graal-run` en PSA restricted, SA + Role borné à `graal-run`, PVC, Deployment, image **par digest** (cosign v3 vérifié si présent sur l'hôte) | image introuvable, refusée (projet privé), sans variante pour l'architecture |
| d. configuration | ConfigMap `graal-edge-agent-config` (`edge-agent.yaml`, `mqtt-url`, `ca.pem`) ; code dans le Secret `graal-edge-enroll` par `--from-file` depuis un fichier 0600 (jamais dans `ps`) ; proxy **avec identifiants** dans le Secret `graal-edge-proxy` | — |
| e. politique | ConfigMap `graal-edge-policy`, posée **une fois** : `registry.example.com/graal-runtime/` par digest, 2 CPU, 4 Gio, 24 h par run | — |
| f. attente | pod démarré (300 s), puis `graal-edge-agent status` dans le pod jusqu'à l'enrôlement et la connexion au broker (120 s) → `site en ligne : <device_id>` ; le Secret du code est alors effacé | CODE REFUSÉ, TLS, PROXY, DNS, RÉSEAU, BROKER |

| Option | Effet |
|---|---|
| `--code XXXX-XXXX` | code d'enrôlement ; facultatif pour rejouer sur un site déjà enrôlé |
| `--name <nom>` | nom du site dans la console (`device_name`) |
| `--image <réf>@sha256:<digest>` | miroir du client ; défaut : l'image que graal-api publie (`graal.edge.agent-image`) |
| `--ca-file <pem>` | CA d'entreprise : contrôles curl et `ca_file` de l'agent. Si le proxy intercepte aussi le TLS vers le registre, l'ajouter au magasin de l'hôte pour que k3s tire les images |
| `--proxy http://[u:mdp@]hôte:port` | défaut : `HTTPS_PROXY`, que `sudo` efface — préférer l'option |
| `--k3s-airgap <archive.tar>` | site sans internet : `k3s` (ou `k3s-arm64`), `install.sh` et `k3s-airgap-images-<arch>.tar.zst` de la release v1.36.5+k3s1 (empreintes vérifiées) ; `edge-agent*.tar` (archive OCI de l'image) facultatif |
| `--uninstall` | supprime `graal-edge` et `graal-run` (runs, clé du device) ; **k3s reste** |

Rejouer la même commande répare : configuration réécrite (une empreinte dans le Deployment relance le
pod si elle change), politique conservée, pod relancé tant que le site n'est pas enrôlé. Les pins de
k3s sont dans le haut du gabarit ; le contrôle de dérive de la CI refuse un écart entre les manifestes embarqués par le script et ceux de `k8s/`.

**Image.** `registry.example.com/graal-runtime/edge-agent:<sha>`, construite par le Trigger
`graal-edge-agent-trigger` (push de `devices/agent/**` sur `main`), scannée (Trivy, bloquant sur
CRITICAL) et signée (cosign, `deploy/cosign.pub`). Projet **public** : le k3s d'un site n'a aucun
identifiant Harbor (un projet privé y rend `pull access denied`). Une seule architecture (amd64)
tant que la CI ne fait pas de multi-arch.

### Installer à la main (sans install.sh)

```bash
export GRAAL_API_URL=https://api.graal.systems
envsubst < k8s/config.yaml > /tmp/config.yaml && cp /tmp/config.yaml k8s/config.yaml
# k8s/kustomization.yaml : remplacer le digest factice par celui de l'image construite
k3s kubectl apply -k k8s/
printf '%s' XXXX-XXXX > /root/code && chmod 0600 /root/code
k3s kubectl -n graal-edge create secret generic graal-edge-enroll --from-file=code=/root/code && rm /root/code
k3s kubectl -n graal-edge rollout restart deploy/graal-edge-agent
k3s kubectl -n graal-edge exec deploy/graal-edge-agent -- graal-edge-agent status   # « enrolled: true »
k3s kubectl -n graal-edge logs deploy/graal-edge-agent | grep -m1 'connecté au broker'
k3s kubectl -n graal-edge delete secret graal-edge-enroll                              # code consommé
```

Sans Secret, `graal-edge-agent enroll --code …` par `kubectl exec` marche aussi. Tant qu'il n'est
pas enrôlé, `run` attend (ou s'enrôle seul si `GRAAL_EDGE_ENROLL_CODE` est posé, ce que fait le
Secret). Proxy d'entreprise : `proxy:` dans `edge-agent.yaml` (ou `GRAAL_EDGE_PROXY`), `NO_PROXY`
respecté ; CA d'entreprise : `ca_file:`.

### Développer

```bash
cd devices/agent && uv sync && uv run pytest && uv run ruff check . && uv run ruff format --check .
uv run graal-edge-agent --config ./edge-agent.yaml status      # hors réseau, aucun secret affiché
docker build -f Dockerfile.edge-agent -t graal-edge-agent:dev .
```

Les tests n'ont besoin ni de cluster ni de broker (faux k3s, faux client paho, faux proxy local).

### Pièges

- **RabbitMQ plafonne la session MQTT à 86 400 s** (`mqtt.max_session_expiry_interval_seconds`,
  mesuré sur 4.3.6 : CONNACK rend `SessionExpiryInterval: 86400` pour 604 800 demandés). Le chart
  (lot E3) doit poser `604800`, sinon une coupure de plus d'un jour perd les commandes en attente.
  L'agent journalise un WARN quand le broker rend moins de 7 j.
- RabbitMQ **ferme la connexion** sur une publication refusée par l'ACL de sujet : l'agent ne publie
  que sur `…/<t>/<d>/evt`, mais un refus côté hook se voit comme une boucle de reconnexions.
- `paho-mqtt` est épinglé à **2.1.0 exactement** : `GraalMqttClient` remplace une méthode interne
  pour le tunnel `CONNECT` (`tests/test_mqtt.py::test_garde_de_version_paho`).
- Perdre le PVC `graal-edge-state` = perdre la clé : ré-enrôler avec un nouveau code.
