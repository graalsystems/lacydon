# ADR 0099 — Relais d'images des sites edge : `/v2/` de l'hôte de l'API, projet public seul, lecture par digest

**Date** : 2026-10-28 · **Statut** : acceptée (Vincent, 2026-10-30 ; en service sur dev et en prod depuis le 2026-10-28) · **Portée** :
`deploy/graal/templates/edge-registry{,-configmap}.yaml`, `_app-vs.tpl` (route `/v2/`), `values*.yaml` (`edge.registry`),
les miroirs d'images de la CI (remplacé le 2026-11-08 par l'image dérivée `runtime-images/edge-registry` : brotli-libs corrigé, CVE-2026-111497, aucun tag amont corrigé), `edge.install.sh.ftl` (`detect_registry_mirror`, `write_registries`),
l'infrastructure de l'exploitant (`fqdnEgress` `relais-images-edge`) · **Complète** :
[ADR 0085](0085-edge-evenementiel-mqtt.md)

## Contexte

L'ADR 0085 promet un site qui n'a besoin que d'une sortie HTTPS vers l'API. La preuve par l'entrée PUBLIQUE
(2026-10-27, `dev/devices/edge-bench/e6-public.sh`, handoff `edge-e6.md`) a montré que c'était faux pour les
images : `registry.example.com` n'a aucun enregistrement DNS public (il ne se résout que par le VPN de l'exploitant). Un site
hors de notre réseau ne tire ni l'agent (`graal-runtime/edge-agent`) ni les runtimes de ses runs
(`graal-runtime/python`…). Les preuves précédentes passaient par le VPN et ne pouvaient pas le voir ; la preuve
publique n'a réussi qu'avec des images préchargées.

Toutes les images dont un site a besoin sont dans le projet Harbor `graal-runtime`, **public** par décision
(enrôlement du locataire chez l'exploitant : « rien de confidentiel et rien qui appartienne à un utilisateur »).

## Options

| # | Option | Verdict |
|---|---|---|
| 1 | Exposer Harbor sur Internet | Écartée : Harbor sert toute la plateforme (tous les locataires) ; on exposerait sa connexion, son API et son administration pour un seul usage, et les sites verraient le nom de l'exploitant dans leurs références |
| 2 | **Relais en lecture seule sous l'hôte de l'API** | **Retenue** |
| 3 | Miroir public (ghcr, Docker Hub) | Écartée : recopie et re-signature à chaque version, publication chez un tiers non souverain |
| 4 | Bundle hors ligne signé | Gardée pour les sites coupés (v1.3 défense, ADR 0085 §9) ; ne remplace pas le chemin en ligne |

Variante écartée de l'option 2 : un relais **authentifié par device**. L'enrôlement est fait par l'agent, dans
son pod : le premier tirage (l'image de l'agent) a lieu AVANT que le site ait une identité. Et le projet est
public : une authentification ne protégerait rien de confidentiel.

## Décision

1. **Un nginx** (`graal-edge-registry`, copie par digest de `nginxinc/nginx-unprivileged:1.29-alpine`, la base
   de la console) relaie Harbor sous `/v2/` de l'hôte de l'API, et **seulement** :
   - `GET|HEAD /v2/` : le défi de Harbor, **realm réécrit** vers `https://<hôte>/v2/_token` (service et portée gardés) ;
   - `GET /v2/_token` : le jeton **anonyme** de Harbor, pour `repository:graal-runtime/<dépôt>:pull` seulement
     (portée encodée ou non, casse exacte) ; l'en-tête `Authorization` du client est retiré ;
   - `GET|HEAD /v2/graal-runtime/<dépôt>/(manifests|blobs)/sha256:<64 hex>` : **par digest seulement**, relayé
     par le chemin NORMALISÉ (`$uri`, celui que le filtre a validé) ; seul un `Bearer` passe (jamais un Basic),
     jamais de cookie, aucun `Set-Cookie` rendu.
   Tout le reste : 404 (étiquettes, catalogue, autres projets, envois) ou 403 (méthodes). Plafonds par adresse
   cliente (`X-Real-IP`) ET global (connexions, débit par connexion), rien de tamponné ni écrit sur disque,
   aucun Secret, aucun état. Realm écrit avec l'hôte de la plateforme ; la route `/v2/` n'est jamais servie sur
   le domaine personnalisé d'un locataire.
2. **Côté site, rien ne change dans les références** : `install.sh` détecte le relais (401 sur `/v2/` avec un
   realm de la MÊME origine) et écrit `/etc/rancher/k3s/registries.yaml` (miroir `registry.example.com` →
   l'origine de l'API), avant le premier démarrage de k3s, ou avec un redémarrage si k3s était déjà là. Un
   `registries.yaml` du site n'est jamais réécrit (avertissement). `--no-registry-mirror` et `--uninstall`
   retirent le fichier écrit par graal (et lui seul). Les
   digests, la politique `allowed_registries` de l'agent et l'épinglage restent ceux d'aujourd'hui.
3. **Signature** : par le relais, `cosign` ne joint pas le registre (et le relais ne sert pas les étiquettes de
   signature) ; pour une image de CE registre, c'est l'empreinte, venue de l'API en HTTPS, qui fait foi —
   comme sur un boîtier sans cosign. Une image `--image` d'un autre registre reste vérifiée par cosign.
4. **Réseau** : la sortie du pod vers Harbor est une `fqdnEgress` de la plateforme hôte (`app: graal-edge-registry`,
   443) — dev d'abord, prod après la preuve.

## Conséquences

- **Prod** : armée seulement après la preuve hors réseau sur dev ; les plafonds globaux protègent Harbor et
  l'entrée publique, un cache reste la réponse si le trafic de tirage grandit.
- Un premier tirage de runtime fait passer ses couches (jusqu'à ~1 Gio chacune) par l'entrée publique et le
  relais : acceptable pour quelques sites ; un cache (registre en mode proxy) viendra si le trafic l'exige.
- N'importe qui peut tirer `graal-runtime` par digest depuis Internet. C'est la propriété déjà décidée de ce
  projet (public dans Harbor) ; le relais n'élargit pas ce qui est lisible, il le rend joignable.
- Les références restent `registry.example.com/...` sur le site (visibles par `kubectl`). Un nom de
  registre `graal.systems` est un changement à part (références, signature, politique de l'agent).

## Preuves

| # | Preuve | Résultat |
|---|---|---|
| 0 | Revue sécurité indépendante du diff (2026-10-28) | 0 bloquant ; 3 majeurs (Basic relayé, chemin brut transmis, pas de plafond global) et 6 mineurs : tous corrigés avant fusion |
| 1 | nginx de l'image, configuration rendue par le chart, contre le vrai Harbor (2026-10-28) | 25/25 : traversées `..` et `%2F` refusées, Basic jamais relayé, portée en majuscules refusée, aucun `Set-Cookie` ; ping 401 + realm réécrit, jeton anonyme (portée encodée), manifeste et plus grosse couche par digest (empreintes vérifiées), HEAD ; refus des étiquettes, du catalogue, d'un autre projet, d'un jeton d'un autre projet ou en écriture, de POST/PUT ; aucun jeton dans le journal |
| 2 | `install.sh` : détection et écriture (`EdgeInstallScriptTest`) | relais détecté → fichier écrit ; rejoué → inchangé ; fichier du site → non modifié ; 404, realm d'un autre hôte, `--no-registry-mirror` → rien ; `--no-registry-mirror` retire le fichier de graal, jamais celui du site |
| 3 | Site hors réseau (hôte d'un autre projet, conteneur systemd isolé, DNS public, sans proxy ni image préchargée), contre dev, 2026-10-28 | install.sh de dev (graal-api 243ac616) : relais détecté, `registries.yaml` écrit avant k3s ; Harbor **introuvable** depuis le site ; image de l'agent tirée par le relais, pod démarré (enrôlement refusé : code factice, attendu) ; runtime python (264 Mo) tirée par le relais en 27 s ; `:latest` refusé (NotFound) ; 42 requêtes de l'adresse publique du site au journal du relais. Site démonté, hôte rendu à l'état initial |
| 4 | Débit public du relais (couche de 28 Mo, de l'hôte hors réseau) | 14 à 17 Mo/s (HTTP/1.1 et HTTP/2). Un premier essai à ~70 Ko/s ne s'est pas reproduit : **non expliqué** (lecture froide Harbor/RGW supposée, non vérifiée) |
| 5 | **Prod, site hors réseau, sans image préchargée** (graal-api fad75fc9, relais à 30 s), 2026-10-28 | 4/4 : installation et mise en ligne en 82 s ; run python `complete` en 187 s (tirage de la runtime par le relais compris), logs relus ; coupure du 443 (table `raw`, prouvée depuis le pod de l'agent) : hors ligne en 110 s, run gardé en file (`published`), livré au retour, `complete` en 17 s ; révocation : lien coupé en 1 s, reconnexion refusée à 5 s. Projet, job, enrôlement supprimés, device révoqué, session console révoquée, hôte rendu à l'état initial |
| 6 | Prod, première passe | ÉCHEC : un flux Harbor → relais figé à 5,2 Mo sur 25 jusqu'au délai de 300 s, tirage de l'agent en échec ; délai ramené à 30 s (#428) |
| 7 | **Cause du flux figé** (2026-10-28) | nginx résolvait Harbor une seule fois ; la sortie est une règle Cilium `toFQDNs` (TTL DNS 60 s, `tofqdns-idle-connection-grace-period: 0s`) : l'IP n'était plus permise une fois l'entrée expirée, connexions neuves ET établies coupées. Mesuré : 36/36 échecs depuis le pod de dev, 0/36 depuis un poste ; une résolution faite dans le pod rouvrait aussitôt le passage. Correctif : `resolver` du cluster, `server … resolve` toutes les 10 s |
| 8 | Après le correctif (#431), 2026-10-28 | dev, pod du relais, après 10 min d'inactivité : 0 échec sur 36 transferts (36/36 avant) ; cache FQDN de Cilium renouvelé seul (échéance repoussée sans trafic) ; prod, par l'entrée publique depuis l'hôte hors réseau, après 10 min d'inactivité : 0 échec sur 24 |
| 9 | Échecs périodiques en prod (2026-10-29/30) | 15 min à une requête par seconde : 21 échecs sur 541, un toutes les ~42 s, chacun bloqué 10 s ; dev : 0. Journal amont (#460) : `uct=0.000` (connexion réutilisée), aucun en-tête. En prod, Harbor se résout en 172.16.3.2 (dev : <ip-interne>, règle `coredns-custom` absente de la prod) et sur ce chemin une connexion persistante meurt en silence au bout d'~40 s. Correctif #461 : `keepalive_time 20s`, `keepalive_timeout 10s`. Après : **0 échec sur 692**, pire 397 ms |
| 10 | Passe complète hors réseau contre la prod après #431 et #461 (2026-10-30) | 4/4 : mise en ligne en 53 s ; run python `complete` en 33 s (187 à 253 s avant : tirage de la runtime par le relais désormais rapide) ; coupure : hors ligne en 86 s, run gardé (`published`) puis livré, `complete` en 6 s ; révocation 1 s / 5 s. Une passe précédente s'était figée : la coupure du banc (table `raw`, port lu avant la traduction d'adresse) jetait aussi pod → apiserver local ; elle exclut désormais 10.42.0.0/15 |
| 11 | **Site derrière un proxy d'entreprise**, contre la prod (2026-10-30) | `e6.sh` : site sans route, seule sortie un squid (CONNECT 443, liste blanche SANS Harbor, adresses publiques) ; install.sh détecte le relais par le proxy ; agent et runtime python tirés par squid puis le relais (journal du relais : 12 requêtes edge-agent, 14 python ; aucun tunnel vers Harbor) ; contrôles 0 à 9 verts (installation 226 s, run python 42 s, annulation, coupure 120 s avec run en file, service continu, révocation, isolement du broker). Une première passe avait échoué : squid joignait l'adresse INTERNE de l'entrée (172.16.1.2, DNS du VPN, donc par le tunnel du poste), alors dégradée (26 à 335 Ko/s ; 0,69 Mo/s mesuré depuis WSL au même moment). **Passager** : remesuré ensuite sur 6 tours, l'entrée interne et Harbor donnent le même débit par le VPN (6 à 7 Mo/s, plafond du tunnel ; IP publique par la box : ~20 Mo/s), depuis WSL comme depuis Docker Desktop. `E6_RESOLVE_PUBLIC=1` reste le bon réglage du banc : un site client passe par l'adresse publique |
