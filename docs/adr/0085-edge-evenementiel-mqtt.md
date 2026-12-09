# ADR 0085 — L'edge devient événementiel : le device écoute ses ordres sur MQTT 5, la plateforme n'entre jamais sur le site

**Date** : 2026-10-19 · **Statut** : acceptée (Vincent, 2026-10-19 : approche événementielle,
transport « solide et reconnaissable par les clients », agent en Python) · **Portée** :
`backend/app` (`system/edge`, `system/domain/{JobManager,EventManager,DeviceManager,EnrollmentManager}`,
`RemoteLoggingManager`), `devices/` (agent et [protocole](../../devices/protocole-v1.md)),
`deploy/graal` (composant `edge`), console (`resources/devices`), `web/apps/mcp` · **Amende** :
l'[ADR 0027](0027-les-devices-refonctionnent-enrolement-public-borne-et-signe.md). Le mode
`kubeconfig` (push par WireGuard) reste possible mais n'est plus le chemin par défaut. M8 (clé
privée générée par la plateforme) est remplacée par une CSR du device. Le reste de 0027
(enrôlement signé, borne de débit, M4, M9, M12) reste valable.

## Contexte : ce qui ne marche pas, mesuré sur `origin/main` 64d3a0a9

L'ADR 0027 a remis en état l'enrôlement et la signature des devices : c'est solide et testé. Ce
qui ne marche pas, c'est **le lien avec un vrai boîtier**. graal-api pilote l'apiserver k3s du
device (*push*) par un tunnel que le dépôt ne fournit pas.

| # | Constat | Preuve | Effet |
|---|---|---|---|
| 1 | Aucun chart ni script ne monte WireGuard, et un pod PSA `restricted` ne peut pas le porter (`NET_ADMIN`) | `deploy/` ; ADR 0027 « Ce que la plateforme exige » | Aucun device réel n'est joignable, ni en dev ni en prod |
| 2 | `graal.devices.allowed-apiserver-cidrs` est vide (vide vaut refus) et n'est posé par aucun chart | `DeviceApiserverPolicy.java:43,254` | Aucun run ne part sur un device |
| 3 | `RunEventWatcher` ne suit que les infrastructures | `RunEventWatcher.java:77-214` | Le statut d'un run sur un vrai device ne bouge jamais. `simulate.sh` n'est vert que parce que son « device » est le cluster de la plateforme |
| 4 | Délais de 2 s, TTL des objets d'1 h | `DefaultKubernetesClientFactory.java:64-67` ; `job.yaml.ftl:105,122` | Échecs en 4G ; logs perdus après une coupure |
| 5 | Environ 10 gestes, 3 acteurs, IP fixe, PKCS#12 en base64 ; pas de statut en ligne, pas de bascule `trusted` dans la console, aucun outil MCP | `devices/agent/README.md` ; `Device.java:29-83` | Rien n'est simple, rien ne se pilote en flotte |

Deux marchés visent l'edge : l'**industrie** (étude
`../website/docs/resources/studies/Atlas/2025-09-08-atlas-isolated-environments.md` : appliance
k3s isolée, Akri, MQTT, mises à jour par clé USB, *survive-site-isolation* ; étude Indus v2 :
*event-driven by default*, *store-and-forward*) et la **défense** (systèmes roulants, équipement
du soldat, réseaux *DDIL* : *denied, disrupted, intermittent, limited*). Dans les deux cas, le lien
est rare, étroit, et le site ne laisse rien entrer.

## Options écartées

| Option | Pourquoi elle est écartée |
|---|---|
| **Tunnel sortant `frp`** (première version de cette ADR ; banc mesuré vert le 2026-10-19, commit `25818fb6`, retiré depuis) | frp est un outil d'attaquant connu : Volt Typhoon s'en est servi ([CISA AR24-038A](https://www.us-cert.cisa.gov/news-events/analysis-reports/ar24-038a)), Trend Micro le classe HackTool, des règles SIEM le détectent comme PUA. Un RSSI public, défense ou OT le refuse, un EDR le met en quarantaine. **Le réseau est sortant, mais le contrôle reste entrant** : la plateforme garde un jeton qui écrit dans le cluster du client. Le couplage reste synchrone (lancer, suivre et lire exigent le lien). La réutilisation « à 100 % » de l'ordonnanceur couvre 30 types de job, dont 4 ont un sens sur un boîtier, et importe ses hypothèses de datacenter (une vingtaine de `create()` avec ownerRefs par uid, watch par cluster) |
| VPN maillé, WireGuard ou équivalent (modèle actuel) | `NET_ADMIN` interdit (règle 4) ; ce VPN est l'infrastructure de l'exploitant, ce qui contredit l'auto-hébergement ; UDP souvent bloqué en sortie |
| Long-poll HTTPS sur une file PostgreSQL | Aucun composant nouveau, mais protocole maison, peu reconnu, bavard sur un lien étroit |
| EMQX | [BSL 1.1 depuis la 5.9](https://www.emqx.com/en/content/license-faq) : gratuit en mono-nœud seulement |
| Mosquitto | Pas de cluster ; l'autorisation par HTTP demande un plugin tiers. **Repli** si RabbitMQ échoue au banc E0 |
| NATS (leaf nodes) | Techniquement fort pour le DDIL, mais peu reconnu des RSSI : un écosystème entier à faire accepter |

## Décision

1. **MQTT 5 est le protocole entre la plateforme et le device.** C'est un standard OASIS (la 3.1.1
   est l'ISO/IEC 20922), connu en industrie (Sparkplug) et évalué par l'OTAN pour les réseaux
   tactiques (IST-150, [FFI](https://www.ffi.no/publikasjoner/arkiv/mobile-tactical-forces-experiments-on-multi-broker-messaging-middleware-in-a-coalition-setting)).
   On s'en tient au MQTT 5 pur : un client peut apporter son broker. Le contrat est dans
   [`devices/protocole-v1.md`](../../devices/protocole-v1.md).
2. **Broker livré : RabbitMQ 4** (MPL 2.0, cluster gratuit, très connu des DSI), avec les plugins
   MQTT et web_mqtt, en **WSS 443** par l'Ingress existant (chemin `/mqtt`, pas de nouveau DNS). Il
   délègue l'authentification et l'autorisation par sujet à graal-api (`rabbitmq_auth_backend_http`
   derrière `cache`), sur une route interne. graal-api parle AMQP à `amq.topic` ; les événements
   arrivent dans une file quorum consommée par toutes ses répliques.
3. **La plateforme n'entre jamais sur le site.**
   - Elle ne détient aucun identifiant du cluster du device.
   - Le device décide : l'agent vérifie la signature de la plateforme sur chaque commande, ce qui
     protège même d'un broker compromis. Il applique sa politique locale (registres autorisés,
     plafonds, types de job) et pose lui-même le gabarit PSA `restricted`.
   - Plus de WireGuard, de liste CIDR, d'IP fixe ni de kubeconfig à sceller en mode `agent`.
4. **Modèle hybride.**
   - Commandes **idempotentes à échéance** pour les runs ponctuels : `not_after` vaut 24 h par
     défaut, au-delà le run est `failed` avec la raison `RUN_EXPIRED`.
   - **État désiré versionné** (`generation`) pour les services continus : il tourne sans lien et
     se reconstruit à la reconnexion.
   - File locale de l'agent rejouée dans l'ordre, idempotente côté plateforme.
5. **Un contrat de run edge, pas des manifestes.** La plateforme envoie une `EdgeRunSpec` versionnée
   (image, commande, env, fichiers, ressources). Le `run.sh` y est rendu par les gabarits existants.
   Les types sur device sont `python`, `docker` (ponctuel ou continu), `bash` et `notebook`. Les
   autres reçoivent un 400 `DEVICE_JOB_TYPE_UNSUPPORTED`.
6. **Pas d'identité de job vers un device en v1.** Code et fichiers partent dans la spec. En v1.1,
   l'agent servira de relais local pour l'identité (Iceberg, MLflow, bibliothèques), ce qui garde
   un seul flux sortant par site.
7. **Le device génère sa clé** et envoie une CSR à l'enrôlement (addition de contrat), ce qui ferme
   M8. Il s'enrôle par **un code court à usage unique**, collé dans la seule commande
   d'installation :
   `curl -fsSL https://<api>/api/v1/edge/install.sh | sudo sh -s -- --code XXXX-XXXX`.
8. **Modes de cible** : `agent` (nouveau, par défaut, additif : `KubernetesTarget.mode` est une
   chaîne libre) et `kubeconfig` (ADR 0027, pour un réseau privé).
9. **Chart** : composant `edge`, faux en prod tant qu'il n'y a pas de client (quota prod 11,2/12 CPU).

## Le parcours

| # | Qui | Geste |
|---|---|---|
| 1 | Admin du locataire | Console › Appareils › **Ajouter un site edge** → nom, lieu → la commande s'affiche, avec un code valable 24 h |
| 2 | Technicien sur site | Colle la commande sur le boîtier Linux. La seule exigence réseau : une sortie vers l'hôte de l'API sur le 443, proxy accepté |
| 3 | — | Le device passe **en ligne** dans la console en moins de 60 s |
| 4 | Utilisateur ou agent MCP | « Exécuter sur : <site> ». Le run passe par en file → livré → en cours → terminé ; logs et résultats remontent |
| 5 | — | Coupure : les services continus tournent, les runs en file partent au retour du lien (ou expirent en le disant), statuts et logs se rattrapent |

## Ce que l'on perd, en le sachant

- Pas d'exec ni de fichiers à la demande sur un device. Les logs arrivent par lots (environ 5 s
  quand le lien est là), pas en flux continu.
- Un second chemin d'exécution (`system/edge`), borné à 4 types de job.
- Un composant à états de plus (le broker).

## Lots et preuves

| Lot | Contenu | Preuve |
|---|---|---|
| D | Cette ADR, `devices/protocole-v1.md` | relecture, gitleaks |
| E0 | Banc `dev/devices/edge-bench/` : device k3d sur réseau interne, sortie squid 443 seulement, RabbitMQ. On mesure MQTT 5 (expiry, will, session persistante), auth HTTP par sujet, WSS à travers squid, coupure | script rejouable vert (go/no-go du broker) |
| E1 | Backend : `system/edge` (outbox, éditeur, consommateur, `EdgeRunSpec`), garde des transitions, logs envoyés, `online`/`last_seen`, hook broker, CSR, code d'enrôlement, contrat additif | `mvnw -T1C verify` vert, tests ajoutés, `OpenApiContractCoverageTest` sans régression |
| E2 | Agent Python `devices/agent/graal_edge_agent` | pytest ; banc E0 avec le vrai agent : run `complete`, logs relus |
| E3 | Chart `edge` | `./deploy/check-charts.sh` |
| E4 | `install.sh` servi par graal-api, console (ajout, pastille, état de livraison, `trusted`) | typecheck, lint, format:check, test, smoke Playwright, capture |
| E5 | MCP `list_devices`, `get_device` | tests MCP, compte de l'ADR 0081 |
| E6 | **Preuve sur dev** : VM hors cluster, sortie 443 via squid ; commande collée → en ligne → run `complete` + logs → annulation → coupure de 2 h → service continu qui tourne | journal horodaté + captures. **Sans E6, rien n'est « fait »** |

## Après la v1

| Palier | Contenu |
|---|---|
| v1.1 | Relais d'identité par l'agent ; crons dans l'état désiré, exécutés localement ; mise à jour de l'agent par l'état désiré |
| v1.2 industrie | Broker local au site ponté vers le hub ; Sparkplug B ; Akri OPC UA/ONVIF/USB ; remontée vers le lac Iceberg |
| v1.3 défense | Bundle hors ligne signé (cosign) sur support amovible ; passerelle DDS (NGVA, STANAG 4754) ↔ MQTT ; agent léger sans k3s pour l'équipement du soldat ; priorités et budget de bande par lien |

## Conséquences

- La seule exigence réseau d'un site est une sortie 443 vers l'hôte de l'API.
- `simulate.sh` (mode `kubeconfig`) reste tel quel ; la preuve du mode `agent` est le banc E0, puis E6.
- À aligner : `docs/strategie/perimetre-v1.md:85`, `positionnement.md:274`, une ligne « edge » dans
  `registre-des-ecarts.md`. Le site ne parle pas de l'edge avant E6 (règle 6, ADR 0023).

## Amendement du 2026-10-23 : révocation (dette 61)

Mesuré sur dev (`e6.sh`, contrôle 8) : un device supprimé garde sa connexion MQTT ouverte et publie
encore, car le plugin MQTT de RabbitMQ ne redemande pas au hook un droit de sujet déjà accordé.
Décision : graal-api coupe la connexion en **supprimant les files de session MQTT** du device par son
compte AMQP, qui reçoit `configure` sur ces seuls noms (mesuré sur 4.3.6 : coupure en 0,01 s), puis le
refait après le cache d'authentification du broker + 2 s.

Écartés : l'API de gestion (`DELETE /api/connections/username/<d>`, mesurée aussi) — elle exige le tag
`administrator`, qui laisserait graal-api créer des utilisateurs internes hors du hook, persistants
sur le PVC (revue sécurité du 2026-10-23) ; la reconnexion périodique de l'agent (un device compromis
ne coopère pas) ; l'attente de la reconnexion (sans borne).
