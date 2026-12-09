# E0 — broker edge : RabbitMQ 4.3.6 convient (GO)

Mesuré le 2026-10-19 par `dev/devices/edge-bench/bench.sh`. Il est rejouable de zéro : `bench.sh`
monte, mesure et démonte en 25 min environ, et rend 0 si tout est vert. Les trois derniers runs
complets sont verts ; le dernier a tourné avec le code exact de ce dossier. Le contrat testé est celui de
[`devices/protocole-v1.md`](../../../devices/protocole-v1.md) ; la décision est l'[ADR 0085](../../../docs/adr/0085-edge-evenementiel-mqtt.md).

## Le banc

- **Device** : k3d `edge-e0-device` (k3s v1.31.14) sur un réseau docker `--internal`, sans port
  publié. Les pods Python (paho-mqtt 2.1.0, MQTT 5, WebSocket, TLS vérifié contre la CA du banc)
  sont en PSA `restricted`. Leur seule sortie est squid, qui n'autorise que
  `CONNECT broker.edge.graal.internal:443`.
- **Broker** : `rabbitmq:4.3.6@sha256:3e5cc232…`, avec `rabbitmq.conf` et `enabled_plugins` de ce
  dossier : WSS 443 sur `/mqtt`, AMQP 5672, ni 1883 ni WebSocket en clair.
- **Auth** : `authsrv.py` (bibliothèque standard seulement, ECDSA P-256 écrit à la main) joue
  `/internal/edge/broker/{user,vhost,resource,topic}` de graal-api. Il vérifie le jeton §5, exige
  `client_id = graal-<d>` et n'accorde que read `graal.v1.<t>.<d>.cmd` et write `…evt`. Le compte
  AMQP `graal-api` est interne au broker : `internal` passe avant `cache → http`.
- **Plateforme** : `plat.py` (pika 1.4.4) publie sur `amq.topic`, avec `expiration`, des
  commandes signées. Il consomme la file quorum `graal.edge.events` (`graal.v1.*.*.evt.#`).

## Résultat (run complet du 2026-10-19, tout VERT, code 0)

| # | Contrôle | Mesure |
|---|---|---|
| 0 | Site isolé | broker injoignable en direct ; squid : `CONNECT broker:443` → 200, `broker:5672` → 403, `1.1.1.1:443` → 403 |
| 1 | Connexion MQTT 5 WSS via squid | jeton valide accepté. Refusés en CONNACK 0x86 : signature fausse, jeton expiré, `exp` au-delà de 3600 s, jeton d'un autre device, `client_id` d'un autre device, anonyme, device inconnu |
| 2 | ACL | seuls `subscribe …/<d>/cmd` et `publish …/<d>/evt` passent. Les refus (cmd de B, evt de B, `#`, `+/cmd`, `<d>/#`, `<d>/evt` en lecture, `<d>/cmd` en écriture, `evt/run`) se terminent par un **DISCONNECT 0x80**, pas par un SUBACK/PUBACK 0x87. Une Will posée sur `…/B/evt` est acceptée au CONNECT, mais refusée à la publication (topic write deny) : rien n'arrive |
| 3 | evt → AMQP, cmd → device | evt QoS 1 reçu dans la file **quorum** ; cmd AMQP livrée au device en 7 ms, QoS 1. Les deux signatures sont vérifiées |
| 4a | Will, kill -9 de l'agent | `presence online:false` signée dans la file AMQP **3,1 s** après le kill. Tout ce délai vient de squid : le tunnel se ferme 3,1 s après la mort du client ; RabbitMQ publie la Will moins de 20 ms après avoir vu la fermeture |
| 4b | Will, coupure réseau (paquets jetés) | **135 s** avec un keep alive de 60 s. Journal : `keepalive timeout in Web MQTT connection`. Le délai dépend du moment du dernier PINGREQ : compter entre 1,5 et 2,5 × le keep alive |
| 5 | Session persistante | `session_present=true` ; 3 commandes publiées hors ligne, reçues dans l'ordre, sans doublon ; à la reconnexion suivante, 0 message |
| 6 | Expiration | une commande à `expiration=3000` placée entre deux à 120 s n'est pas livrée après 10 s hors ligne. **Le device ne voit PAS de *Message Expiry Interval*** (propriété absente), même pour celles qui sont livrées |
| 7 | Coupure de 600 s | 3 commandes publiées à +150, +300 et +450 s, livrées dans l'ordre et une seule fois. La dernière arrive 10 s après le retour du lien (reconnexion paho, plafond de 15 s entre deux essais), avec `session_present=true`, puis `presence online:true` |
| 7a | Inactivité, échéance du jeton | 0 déconnexion en 150 s avec un keep alive de 60 s, et 0 avec 90 s. Le témoin à 90 s a un jeton de 60 s, échu depuis 90 s : le jeton n'est vérifié qu'au CONNECT |
| 8 | Charge (`docker stats`, moyenne de 5 relevés) | au repos : 140 à 153 Mio, 1 à 4 % d'un cœur. Avec 20 devices connectés (20 WSS, 20 files de session) : 152 à 165 Mio, moins de 1 %. Environ **0,6 Mio par device** connecté, en ordre de grandeur |

## Ce que RabbitMQ fait exactement (et ce que le protocole doit en retenir)

- **Expiration** : la propriété AMQP 0.9.1 `expiration` est un TTL par message, appliqué par le broker.
  Le message expiré n'est jamais livré, même s'il est coincé derrière un message plus long. En
  revanche, elle **n'est pas traduite** en *Message Expiry Interval* MQTT 5 vers le device. C'est
  `not_after`, dans la charge signée, qui fait foi côté agent : la phrase « Aussi posé en message
  expiry interval MQTT » du §4.1 vaut côté broker seulement.
- **Ce que le broker demande réellement au backend HTTP** (en plus des sujets du §5) :
  `resource exchange amq.topic read|write` et
  `resource queue mqtt-subscription-graal-<d>qos1 configure|read|write`. `client_id` arrive sur
  `user`, `vhost` et `resource`, et en `variable_map.client_id` sur `topic`. **Lier `client_id` à
  `<d>` est obligatoire** : sans ce lien, un device reprend la session d'un autre et lit ses commandes
  en file. `user` est appelé deux fois par connexion. Un refus d'authentification coûte environ 3 s au client.
- **Jeton** : il n'est vérifié qu'au CONNECT. Une connexion ouverte survit à son `exp` (mesuré en
  7a ; pas de ré-authentification MQTT 5 dans RabbitMQ). Révoquer un device revient donc à fermer sa
  connexion côté broker (à prévoir en E1), et l'agent doit refaire son jeton à chaque reconnexion.
- **Sessions** : file classique `mqtt-subscription-graal-<d>qos1`, `x-expires` = 604800000. Le plafond
  par défaut de `mqtt.max_session_expiry_interval_seconds` est **86400 (1 j)** : il faut le monter
  à 604800. Ces files ne sont pas répliquées (`mqtt.durable_queue_type = quorum` existe, à poser
  dès le premier jour d'un cluster).
- **Non utilisé par le protocole, donc sans effet** : QoS 2 (déconnexion 0x9B), abonnements
  partagés (absents), messages retenus (par nœud).

## Pièges

- `web_mqtt` coupe une WebSocket inactive après ~60 s. Avec un keep alive MQTT de 90 s, la
  connexion tombe toutes les ~65 s (mesuré) ; à 60 s, la marge n'est que de quelques secondes.
  D'où `web_mqtt.ws_opts.idle_timeout = 180000`.
- `rabbitmqctl -q` qui lit stdin (`add_user` sans mot de passe, `import_definitions`) ne rend jamais
  la main. On importe des définitions sans `-q`, et l'import est asynchrone.
- Un `docker exec` en root avant le premier démarrage crée `.erlang.cookie` en root, et le serveur
  meurt en `eacces`. Il faut toujours `docker exec -u rabbitmq`.
- `list_connections` et `list_mqtt_connections` ne montrent pas les connexions web_mqtt. Le compte
  vient de `rabbitmq-diagnostics status` (« Connection count »).
- Refus d'ACL = DISCONNECT 0x80. Un agent qui se reconnecte en boucle sur un sujet interdit doit
  s'en rendre compte : c'est une erreur de configuration, pas une panne réseau.
- paho 2.x : passer `clean_start=False` explicitement. Renouveler jeton **et** Will dans
  `on_pre_connect`, sinon la reconnexion après 1 h présente un jeton expiré.
- Banc : k3s refuse un réseau `--internal` sans route par défaut (route on-link posée par un
  `k3d-entrypoint`). `ubuntu/squid` sort en 1 sans message avec `access_log stdio:/dev/stdout`.
  Le `date` du poste (uutils) ignore `%3N`. gitleaks prend
  `auth_http.topic_path = http://hôte:8000/…` pour une clé : on garde des URL sans port.
- Pas de `docker build` (le verrou « lourd » du poste attend souvent derrière plusieurs `verify`) :
  l'image Python est un `pip install` dans un conteneur jetable, suivi d'un `docker commit`. Ses
  versions sont celles de `py.Dockerfile`.

## Non vérifié

Cluster RabbitMQ (un seul nœud ici) et bascule d'un nœud ; passage par l'Ingress NGINX réel (le
banc termine TLS dans RabbitMQ) ; vrai lien 4G (latence, MTU) ; plus de 20 devices ; révocation d'une
connexion ouverte ; publication des commandes en AMQP 1.0 (dont le TTL serait peut-être traduit en
*Message Expiry Interval*) ; Mosquitto (inutile : GO).

## Fichiers

`bench.sh` (banc), `authsrv.py` (auth HTTP, stdlib), `device.py` et `edgelib.py` (côté device),
`plat.py` (côté plateforme), `rabbitmq.conf` et `enabled_plugins` (configuration minimale retenue),
`squid.conf`, `py.Dockerfile`. Les secrets du banc (CA et clé TLS, clés P-256 de la plateforme et
des 26 devices, mot de passe AMQP) sont générés dans `E0_WORK` (0700, supprimé par `down`) et ne
passent sur aucune ligne de commande.

---

# `e2e.sh` — preuve de bout en bout LOCALE de l'edge (avant E6)

Le banc E0 ci-dessus éprouve le **broker** avec des acteurs simulés. `e2e.sh` éprouve le **produit** :
le vrai graal-api (le jar du dépôt), le broker configuré **par le rendu du chart**, et le vrai agent
(`devices/agent`, image construite depuis `Dockerfile.edge-agent`) sur un k3s isolé dont la seule sortie
est squid. Tout passe par l'API REST réelle, avec un jeton d'utilisateur Keycloak (`platform-admin`).

```sh
E2E_JAR=backend/app/target/graal-api.jar dev/devices/edge-bench/e2e.sh          # all : down → up → test → down, code 0 si tout est VERT
dev/devices/edge-bench/e2e.sh up | test | down                                    # par étape ; `all --garder` ne démonte pas
```

Variables : `E2E_JAR` (copié dans `E2E_WORK` au `up`), `E2E_WORK` (défaut `~/.cache/graal-edge-e2e/work`,
0700, secrets générés, supprimé par `down`), `E2E_NOT_AFTER` (défaut `PT2M`, posé dans
`GRAAL_EDGE_RUN_NOT_AFTER` pour le contrôle 5b), `E2E_CUT_S` (coupure, défaut 60 s),
`E2E_CONTOURNEMENT_DLX=1` (élargit les droits AMQP pour un jar antérieur au correctif de P ; défaut 0), `E2E_AGENT_BUILD=docker` (vrai `docker build`, sous le verrou lourd).
Durée : `up` ≈ 8 min, `test` ≈ 35 min.

## Le montage (noms `edge-e2e-*`, rien de partagé)

| Pièce | Ce qui tourne |
|---|---|
| Plateforme (réseau `edge-e2e-plat`) | PostgreSQL, Keycloak, SeaweedFS : images et init de `dev/compose.yaml` (`dev/postgres/init`, `dev/keycloak/admin-realm.json`, `dev/seaweedfs`). Ports de l'hôte libres choisis au `up` (127.0.0.1 seulement). |
| graal-api | le jar sur `eclipse-temurin:25-jre` (digest de `backend/Dockerfile`), uid 10001, rootfs en lecture seule. Environnement = **ConfigMap rendue par `helm template deploy/graal`** (edge armé, `hookPort: 8082`) + URL locales (comme `dev/api-image.sh`). Alias `graal-api-svc.graal.svc`, le nom que le chart écrit dans la config du broker. Clé de signature générée, passée par `-e` (environnement du client docker, jamais en argument). |
| Broker | `rabbitmq:4.3.6` (digest du banc E0), `/etc/rabbitmq` = **les fichiers de `edge-configmap.yaml` rendus** ; l'init-container `render-definitions.sh` est rejoué tel quel. Alias `graal-edge-svc.graal.svc`. |
| Ingress | nginx 1.28 (proxy Docker Hub de harbor), TLS au nom `app.edge-e2e.internal` (CA jetable) : `/internal` 404, `= /mqtt` → web_mqtt 15675 (WebSocket, sans tampon, 3600 s), `/` → API avec `X-Real-IP` — ce que fait `_app-vs.tpl`. |
| Site (réseau `edge-e2e-site`, `--internal`) | k3d `edge-e2e-device` (k3s v1.31.14, aucun port publié, local-path gardé pour le PVC), images préchargées (agent, image des runs, local-path, busybox). Squid : seule sortie, `CONNECT app.edge-e2e.internal:443` seulement. |
| Agent | manifestes de `devices/agent/k8s` appliqués comme `install.sh` (namespaces, RBAC, PVC, politique, ConfigMap `edge-agent.yaml` + `ca.pem` + `mqtt-url`, Secret `graal-edge-enroll` depuis un fichier, Deployment avec l'image locale). Politique par défaut **inchangée** (`registry.example.com/graal-runtime/`, `require_digest: true`). |
| Seed | `dev/seed/seed.py --tenant graal-admin --sans-env --sans-donnees --etapes locataire,projet` (mode essai : locataire plateforme, `platform-admin`, projet `previsions`), `GRAAL_DEV_ENV` et `--data-dir` dans `E2E_WORK` : `dev/.env` n'est ni lu ni écrit. |

## Les contrôles

| # | Contrôle |
|---|---|
| P | graal-api déclare et consomme `graal.edge.events` avec les droits AMQP **rendus par le chart** |
| 0 | site isolé : aucun port, Ingress injoignable en direct, squid ne laisse que `CONNECT app:443` |
| 1 | `POST /enrollments` → `code` + `install_command` ; l'agent s'enrôle seul (`POST /edge/enroll` par squid) ; device `online`, `mode: agent`, nom et lieu de l'enrôlement, nom d'hôte dans `properties.hostname` |
| 2 | `GET /edge/keys` : signature vérifiée (openssl), liste appliquée par l'agent (`platform-keys.json` format 2) |
| 3 | job `python` (mode `module`) avec `device_id` : `delivery` accepted, `complete`, logs relus, `GRAAL_RUN_RESULTS` remontés |
| 4 | annulation d'un run long : `killed`, Job retiré du site |
| 5a / 5b | squid arrêté : run lancé pendant la coupure livré et `complete` au retour ; run échu → `failed` `RUN_EXPIRED`, jamais lancé |
| 6a / 6b / 6c | service docker continu : tourne pendant la coupure ; arrêt (`killed`) → retiré par l'état désiré ; suppression du job → retiré |
| 7a / 7b / 7c | second device (vrai code + CSR) refusé sur le sujet du premier ; commande signée par une autre clé, publiée sur `amq.topic` avec le compte AMQP de graal-api, rejetée par l'agent ; `/internal/edge/broker/user` 404 sur 8080 et par l'Ingress, servi sur 8082 |
| 8 | `spark` → 400 `DEVICE_JOB_TYPE_UNSUPPORTED` ; job avec identité → 400 `DEVICE_IDENTITY_UNSUPPORTED` |

## Pièges (mesurés en montant ce banc)

- **Une image importée dans k3s n'a pas de référence `@sha256:`** (`crictl … repoDigests: []`) et l'import
  d'une archive `docker save` régénère le manifeste (digest ≠ celui de harbor). La politique de l'agent
  exige un digest : le banc relit le digest dans `ctr images ls` et pose la référence (`ctr images tag`),
  ce que fait un pull par digest sur un vrai site. `GRAAL_RUNTIME_IMAGE_PYTHON` reçoit cette référence.
- **`kubectl apply` des namespaces perd la course du SA `default`** (AlreadyExists) : trois essais, comme
  `apply_quoted` d'`install.sh`.
- **Jeton broker ≤ 300 s** : `edgelib.make_token` passait 900 s (accepté par `authsrv.py`, refusé par
  graal-api : « token expired or valid for more than 300 s »). Défaut ramené à 240 s.
- **Le masquage des codes d'enrôlement de l'agent mange des segments d'UUID** (`[A-Z2-9]{4}-[A-Z2-9]{4}` :
  `47c9ad43-[code masqué]-9a43-…`). Une recherche par id complet dans le journal de l'agent échoue.
- `curl --data-urlencode "password@fichier"` envoie aussi le saut de ligne final.
- Pas de `docker build` par défaut (le verrou lourd avait onze `verify` en file le 2026-10-19) : les étapes
  de `Dockerfile.edge-agent` sont rejouées dans un conteneur jetable puis `docker commit`, comme l'image
  Python du banc E0.
- `POST /tenants/{id}/storage` rend 500 sur ce jar (`NoSuchMethodError okio.Okio.socket` : `okhttp-jvm 5.3.2`
  et `okio 3.6.0` dans `BOOT-INF/lib`, aussi sur les images `graal-api:cat-moteurs` et `hadoop-demo`) :
  aucune bibliothèque fichier possible, les jobs python passent par `module` (`python3 -m timeit -n 1 -r 1 …`).

## Résultat (run `all` complet du 2026-10-21, jar du verify de 10:44, sortie 0 : 16 VERTS)

| # | Résultat | Mesure |
|---|---|---|
| P | VERT | `graal.edge.events` quorum, 2 consommateurs, avec les droits AMQP rendus par le chart |
| 0, 1, 2 | VERT | site isolé ; device en ligne en 45 s, `mode: agent`, nom et lieu de l'enrôlement ; liste des clés vérifiée et appliquée |
| 3 | VERT | run python `complete` en 15 s, `delivery: accepted`, log relu, résultats `{"ok":1}` |
| 4, 5a, 5b | VERT | `killed` + Job retiré en 3 s ; run en file pendant 60 s de coupure → `complete` 6 s après le retour ; run échu → `failed` `RUN_EXPIRED` en 182 s, jamais lancé |
| 6a, 6b, 6c | VERT | service docker : même pod, 0 redémarrage, 11 « tick » pendant la coupure ; kill → Deployment retiré en 3 s ; `DELETE /jobs/{id}` → retiré en 3 s |
| 7a, 7b, 7c, 8 | VERT | B ne lit pas le sujet de A ; commande falsifiée → `UNKNOWN_KID`, aucun Job ; hook 404 sur 8080 et par l'Ingress, `deny` sur 8082 ; refus nommés 400 |

Journal de graal-api : 0 ligne ERROR ; agent : 0 ERROR.

Le run du 2026-10-19 (sortie 1) avait trouvé quatre défauts, corrigés depuis : dead-letter par l'échange
par défaut refusée par les droits du chart (P), `read_namespaced_pod_log` rendu en `"b'…'"` par
kubernetes 36 (3), NPE sur le run d'un service sur device (6b), service jamais retiré à la
suppression du job (6c). Hors edge : okhttp 5 apporté par l'exporteur OTLP cassait `POST
/tenants/{id}/storage` (branche `fix/otel-sans-okhttp5`).

Démontage vérifié : 0 conteneur, 0 cluster, 0 réseau `edge-e2e*`, `E2E_WORK` supprimé.

## `e6.sh` — la preuve E6 CONTRE DEV (VM derrière squid)

`dev/devices/edge-bench/e6.sh up|install|test|down|all` (bash). Une « VM » ubuntu 24.04 + systemd sur
un réseau docker `--internal` (route par défaut vers un pare-feu qui jette tout), un squid comme seule
sortie (CONNECT 443 vers une liste blanche : l'API de dev, Harbor, GitHub pour k3s, Docker Hub pour ses
images système) ; `install` colle la commande d'installation servie par dev (`https_proxy` +
`--proxy`), `test` joue run python, annulation, service continu et une coupure de `E6_CUT_S` secondes
(défaut 7200) avec un run lancé pendant, puis supprime ce qu'il a créé sur dev. Résultat et défauts
trouvés : `docs/handoff/edge-e6.md` § Preuve E6.

Pièges de ce poste (Docker Desktop sous WSL) : les conteneurs bridge ne résolvent aucun nom et l'hôte de
dev est une adresse du VPN de l'exploitant — squid reçoit les adresses de sa liste blanche par `--add-host` ; les images
passent par `crane` (le démon n'atteint ni Docker Hub ni Harbor de façon fiable) ; le proxy est donné aux
pods par son IP. Variables : `E6_USER` (un administrateur du locataire : `admin-demo` sur `energie-demo`),
`E6_CONTOURNEMENT_NO_PROXY=1` (pour un `install.sh` antérieur à #233 seulement).
