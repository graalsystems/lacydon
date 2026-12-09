# ADR 0027 — Les devices refonctionnent : enrôlement public borné et signé

**Date** : 2026-09-30 · **Statut** : acceptée · **Portée** : `backend/app` (`system/domain`,
`system/api`, `system/scheduler/k8s`, `app/security`), `devices/agent/`, `dev/devices/`, console
(`resources/devices`, `admin/devices`) · **Lève** : la ligne « devices » de la décision D1 de
`docs/revue/2026-09-28.md` (« 501 pour … devices … »)

## Contexte

**Décision de Vincent, 2026-09-30** : « je veux que tout refonctionne (les devices…) ». Les
devices ne passent donc **pas** en 501 : ils refonctionnent.

Un *device* est une appliance qui fait tourner **son propre k3s**, jointe par un tunnel WireGuard,
avec Akri pour exposer ses périphériques USB (caméra) aux pods. graal le pilote comme une
infrastructure : un run avec `device_id` part sur le cluster de l'appareil.

Le cycle existant (legacy `team/client/itx/**`, porté dans `DeviceManager`) :

1. un utilisateur crée un **enrôlement** (`POST /enrollments`) : la plateforme génère une clé racine
   et un certificat signé par elle, portant le locataire (OID `2.5.4.97`), l'enrôlement
   (`2.5.4.45`) et l'URL de l'API (`2.5.4.87`), puis **jette la clé privée racine** : seul ce
   certificat pourra jamais être vérifié contre la clé publique gardée en base ;
2. l'appareil poste ce certificat dans un PKCS#12 (alias `device`, mot de passe vide) sur
   **`POST /devices`, route publique** — il n'a pas encore de jeton ;
3. la réponse porte la **clé privée de l'appareil**, générée par la plateforme, rendue une fois et
   jamais stockée (la table ne garde que la clé publique) ;
4. l'appareil signe ensuite ses requêtes (`Authorization: GRAAL-HMAC-SHA256 …`) et pose son
   `target.kubeconfig` par `PATCH /devices/{id}`.

La revue sécurité du 2026-09-29 avait tranché « option a » — `POST /devices` reste public, le vrai
contrôle est la signature de l'enrôlement, le corps est borné (`DeviceRegistrationBodyLimit`,
64 Kio, 413) — mais cette décision n'existait qu'en **commentaire de code**
(`GraalSecurityConfig`, `backend/CLAUDE.md` dette 32). Cette fiche la trace.

### Ce qui ne marchait pas, mesuré le 2026-09-30 sur la pile locale

| # | Défaut | Effet |
|---|---|---|
| 1 | `CN=Root certificate for enrollment <uuid>` fait 68 caractères ; BouncyCastle 1.86 applique la borne RFC 5280 (64) | **`POST /enrollments` → 500 à chaque appel** : aucun device ne pouvait naître |
| 2 | URL de l'API lue par `getOrDefault(...).toString()` dans les métadonnées du locataire | NPE → 500 pour tout locataire sans `api-endpoint` (c'est le cas de `graal-admin`) |
| 3 | `findDeviceById` rendait un `Mono` **vide** sans contexte de sécurité | l'ordonnanceur « ne trouvait » pas l'appareil, sans erreur |
| 4 | Un device enrôlé sans kubeconfig : `(KubernetesTarget) null` | run → 500 anonyme ; `DELETE /projects/{id}` échouait en balayant les devices |
| 5 | PKCS#12 illisible, extension absente, enrôlement inconnu, certificat non signé par l'enrôlement | 500 (`RuntimeException`, NPE) ou 200 à corps vide, au lieu d'un refus nommé |

## Menaces, et ce qui y répond

| # | Menace | Avant | Décision |
|---|---|---|---|
| M1 | **Rejeu d'une requête signée** | La signature portait sur `"<deviceId>\n"` : **aucun nonce, aucun horodatage**, la même valeur pour toutes les requêtes de l'appareil, pour toujours. Capturée une fois (proxy, `set -x` de l'agent legacy, capture réseau), elle permettait n'importe quel `PATCH` | Format **`GRAAL-DEVICE-V2`** : la signature couvre `méthode`, `chemin`, `X-Tenant`, `X-Graal-Date` (secondes Unix), `X-Graal-Nonce` (16–128 `[A-Za-z0-9_-]`) et `X-Graal-Content-SHA256` (empreinte du corps). **Fenêtre** `graal.devices.signature.max-skew` (défaut 5 min) ; **nonce à usage unique** par appareil, retenu deux fois la fenêtre. La forme du legacy est refusée (400 `INVALID_SIGNATURE`, raison dite). `DeviceRequestVerifierTest` |
| M2 | **Corps substitué** sous une signature valide | Le corps n'était pas signé | L'empreinte est signée, et le handler compare le corps reçu à l'en-tête avant de l'appliquer (`DeviceHandler#patchBody`) ; obligatoire sur un `PATCH` signé |
| M3 | **Un device réécrit un AUTRE device** | `update … where id = <id du document patché>` : un `PATCH /id` signé par A réécrivait B | L'id, la clé publique et `created` ne se patchent pas (`DeviceManager#updateDevice`). `DeviceEnrollmentTest` |
| M4 | **Kubeconfig hostile** posé par le device | Vérifié seulement à l'usage | `KubeconfigPolicy` (pas d'exec-plugin, d'auth-provider, de fichier local, de proxy, de TLS désactivé) **à l'écriture**, en plus de l'usage ; mode **`kubeconfig` seulement** — `in-cluster` / `frompod` feraient tourner les runs du device sur le cluster de graal-api avec le ServiceAccount de la plateforme (400 `INVALID_DEVICE_TARGET`) |
| M5 | **Un humain** redirige un device vers un cluster arbitraire | `DEVICE_EDIT` suffisait | Même règle que R0.4 pour les infrastructures : un humain ne change le kubeconfig d'un device que s'il est **administrateur de la plateforme** (403 `KUBECONFIG_PLATFORM_ADMIN_ONLY`) ; le device lui-même, par signature, le peut — c'est son cluster |
| M6 | **Vol du certificat d'enrôlement** (clé USB oubliée) | Valable jusqu'en 2035, réutilisable jusqu'à la création | Échéance `graal.devices.enrollment.ttl` (défaut 7 jours) dans le certificat **et** contrôlée contre `enrollment.created` ; l'enrôlement est **supprimé avant** la création du device : un second `POST` du même certificat est refusé. Révocation = `DELETE /enrollments/{id}` |
| M7 | **Déni de service** sur la route publique | — | Corps borné (64 Kio, 413) — acquis du 2026-09-29. **Reste à faire : une limite de débit** par adresse (`X-Real-IP`, règle 10), dette 32 |
| M8 | **Interception de la réponse d'enrôlement** (elle porte la clé privée) | idem | TLS obligatoire entre le device et l'API. Amélioration écartée pour cette fiche : que le device génère sa clé et envoie une CSR — change le contrat de `POST /devices` |
| M9 | **Un device lit les secrets des runs qu'il reçoit** (son cluster est contrôlé par un membre du locataire) | Le Secret du run (identité + clés RGW du locataire) partait vers tout device | **Révisé le 2026-10-01** (revue, point 3) : clés RGW **jamais** vers un device (400 `DEVICE_S3_UNSUPPORTED`, et retirées du Secret par l'ordonnanceur) ; identité du job seulement vers un device **`trusted`**, drapeau posé par l'administrateur de la plateforme seul (400 `DEVICE_NOT_TRUSTED`). ADR 0025, section « cluster externe » |
| M11 | **SSRF par l'adresse de l'apiserver** (revue du 2026-10-01, point 2) | `server: http://127.0.0.1…`, `169.254.169.254`, low-code, Keycloak, balayages : graal-api s'y connectait à chaque run | `DeviceApiserverPolicy` : https, `certificate-authority-data`, adresse dans `graal.devices.allowed-apiserver-cidrs` (**vide par défaut = refus**), jamais bouclage / link-local / any / multicast ni `graal.devices.forbidden-cidrs` ; à l'écriture ET au lancement de chaque run ; `server` en **IP littérale** (IPv4 pointée ou IPv6), tout nom d'hôte et toute notation détournée refusés — rebinding DNS (revue de contrôle du 2026-10-01, N2) ; aucune redirection suivie par les clients Kubernetes (N1) |
| M12 | **Enrôlement par n'importe quel jeton du locataire** (revue du 2026-10-01, point 1) | `POST /enrollments` sans aucun contrôle : un agent MCP devenait device | `/tenant/admin` exigé, comme pour une infrastructure |
| M10 | Deux `POST /devices` simultanés du même certificat | — | Fenêtre de quelques millisecondes entre lecture et suppression de l'enrôlement ; exige de posséder le certificat. Accepté |

**Limite assumée de M1** : le registre des nonces est en mémoire, local au processus. Il suppose une
réplique, comme le reste de `graal-api` (dette 23). À deux répliques, un rejeu dans la fenêtre vers
l'autre réplique passerait : il faudra une table à clé unique `(device_id, nonce)`.

## Décision

1. **Option a, confirmée** : `POST /devices` reste public ; le contrôle est la signature de
   l'enrôlement (certificat vérifié contre la clé publique de l'enrôlement, dans sa validité, TTL),
   le corps est borné. `GraalSecurityConfig.PUBLIC_MATCHER` renvoie à cette fiche.
2. **Requêtes signées v2** (M1, M2) : format ci-dessus, fenêtre de 5 min, nonce unique. Le nom du
   schéma `GRAAL-HMAC-SHA256` est conservé (c'est une signature ECDSA P-256/SHA-256, pas un HMAC).
3. **Refus nommés** : `ENROLLMENT_REFUSED`, `INVALID_SIGNATURE` (avec sa raison),
   `INVALID_DEVICE_TARGET`, `DEVICE_NOT_READY` (run vers un device sans kubeconfig),
   `DEVICE_NOT_FOUND` — tous en 400, comme le reste du contexte `system`.
4. **Services Akri paramétrés** : `graal.devices.edge.namespace|service` (défaut
   `addons-dev-edge/edge-edge-svc`) et `graal.devices.video.namespace|service` (défaut
   `addons-dev-device/akri-udev-video-svc`) ; leur absence est journalisée en WARN en nommant
   l'appareil, le service, la cause (introuvable, sans adresse, 403) et la conséquence, sans faire
   échouer le run (`DeviceLocalServices`).
5. **URL de l'API dans le certificat** : `graal.devices.api-endpoint` (`GRAAL_DEVICES_API_ENDPOINT`),
   puis les métadonnées du locataire, sinon l'extension est omise et l'agent exige `GRAAL_API`.
6. **Agent dans le dépôt** : `devices/agent/` (script POSIX + unité systemd), paramétré par
   variables, sans aucun secret ; `dev/devices/simulate.sh` joue le cycle complet sur k3d.

## Ce que la plateforme exige d'un device

| Exigence | Pourquoi |
|---|---|
| Un Kubernetes (k3s) dont l'apiserver est joignable **depuis graal-api** par le tunnel WireGuard, en TLS vérifié (`certificate-authority-data`, jamais `insecure-skip-tls-verify`) | M4 ; `KubeconfigPolicy` refuse le reste |
| Côté plateforme : la plage des adresses WireGuard des devices déclarée dans `graal.devices.allowed-apiserver-cidrs` (`GRAAL_DEVICES_ALLOWED_APISERVER_CIDRS`), et `graal.devices.forbidden-cidrs` aligné sur les CIDR pods/services du cluster de la plateforme | M11 ; vide = aucun device ne reçoit de run |
| Pour un job à identité : le device marqué `trusted` par l'administrateur de la plateforme | M9 ; jamais de bibliothèque fichier ni de source S3 low-code vers un device |
| Un namespace nommé comme **`GRAAL_RUN_NAMESPACE`** de la plateforme (`graal-run`), en **PSA `restricted`** | l'ordonnanceur crée tout dans `namespaceUtils.getRunNamespace` — il ne lit pas de namespace dans la cible |
| Un ServiceAccount **`graal-runner`** (`GRAAL_RUNNER_SERVICE_ACCOUNT`) sans Role | les pods de job le portent |
| Pour graal-api : un ServiceAccount et un **Role namespacé** équivalent à `graal-scheduler` (`dev/k3d/manifests/`), jeton dans le kubeconfig posé par l'agent. **Jamais `cluster-admin`** (le legacy liait un jeton d'amorçage à `cluster-admin`) | règle 8 de `backend/CLAUDE.md` |
| Un CNI qui **applique** les NetworkPolicy (k3s : oui) | ADR 0019 |
| Depuis ses pods : l'accès à l'image de runtime (Harbor ou miroir) et, si le job porte une identité, secrets ou bibliothèques, à `GRAAL_API_INTERNAL_URL` et à Keycloak | `pull-secrets-and-files` ; l'identité du job doit alors avoir **`Device Reader`** sur le device (comme `Infrastructure Reader`, dette 28) |
| Une horloge synchronisée (NTP) à moins de 5 min | fenêtre de M1 |
| Optionnel : Akri et le service de métadonnées, plus un Role donnant à graal-api `get endpoints` dans leurs namespaces | sinon « absent (403) » est journalisé, le run part sans `VIDEO_BROKER_IP` |
| La clé privée reçue à l'enrôlement, en `0600`, propriétaire root | c'est l'identité du device |

## Conséquences

- `POST /enrollments` fonctionne (défauts 1 et 2), `POST /devices` refuse en le disant, un run sur
  device part ou dit pourquoi il ne peut pas partir. Preuve de bout en bout : `dev/devices/simulate.sh`.
- Un agent du legacy (signature v1) est **refusé** : il faut l'agent de `devices/agent/`. Aucun
  device n'est en service à cette date, la rupture ne casse rien.
- **Restent à faire** : la limite de débit de `POST /devices` (M7) ; la CSR générée par le device
  (M8) ; le registre de nonces partagé à deux répliques (M1) ; l'affectation du rôle
  `Device Owner` au créateur de l'enrôlement (aujourd'hui un device créé sans jeton n'a pas de
  propriétaire : seuls les administrateurs du locataire le voient) ; la déclaration des en-têtes
  `X-Graal-*` au contrat (addition, à intégrer par l'orchestrateur).
