# ADR 0028 — Les espaces de travail sont servis par graal-api : un Deployment et un Service dans `graal-run`, l'authentification et le droit vérifiés par graal-api

**Date** : 2026-10-02 · **Statut** : acceptée (orchestrateur, 2026-10-02) · **Portée** : `backend/app` (scheduler Kubernetes,
relais `WorkspaceProxyFilter`), `web/apps/console` (bouton « Ouvrir »), `deploy/` (clés d'images),
`backend/CLAUDE.md` règles 8 et 9 · **Chantier** : C13

## Contexte

`KubernetesWorkspaceSchedulerAdapter` crée, par espace de travail, dans `graal-run` :

- un Secret `dockerconfigjson` (contraire à la règle 9) ;
- un ServiceAccount et un RoleBinding vers le ClusterRole `edit` (contraire à la règle 8). Le code
  utilisateur de l'espace pilotait donc tout le namespace des runs ;
- un Ingress, et des sidecars hors Harbor (`nginx:1.14.0`, `janeczku/go-dnsmasq`,
  `quay.io/oauth2-proxy`), que Kyverno `only-harbor-images` refuse.

L'oauth2-proxy par espace **authentifiait sans autoriser** : `--email-domain=*` laissait entrer
tout utilisateur du realm du locataire, quels que soient ses droits sur l'espace. Derrière lui,
code-server tournait en `--auth none`.

Les clés `graal.runtime.images.vscode` et `.jupyter` sont vides : les deux types répondent 501.

## Options

| | Option | Autorisation par espace | Objets dans `graal-run` | Coût |
|---|---|---|---|---|
| A | **graal-api fait le relais**, avec un cookie de session signé émis après le contrôle RBAC, et l'identifiant de l'outil ajouté à chaque requête | Oui : le RBAC de graal | Deployment, Service, NetworkPolicy | M |
| B | oauth2-proxy par espace, image recopiée dans Harbor | Non : oauth2-proxy ne connaît pas le RBAC de graal (au mieux des groupes Keycloak, qui n'existent pas par espace) | + un Secret pour le client OIDC, + un Ingress | S, mais garde la faille |
| C | Un oauth2-proxy unique dans `graal` + `auth_request` vers graal-api | Oui | Deployment, Service | L : un composant de plus, une configuration nginx par espace ou un routage dynamique |

Et, pour A, **où servir l'espace** :

| | Hôte | Verdict |
|---|---|---|
| A1 | `app.<domaine>/api/w/<id>/`, l'origine de la console | **Refusé** (revue sécurité du 2026-10-02, bloquant). Le code de l'espace (sortie HTML/JS d'une cellule, extension VS Code) s'exécute sur l'origine de la console. Il peut rejouer un `authorize prompt=none` dans un iframe et lire le `code` sur l'URI de retour de la console, donc voler le jeton de quiconque ouvre l'espace, jusqu'à l'administrateur du locataire |
| A2 | Un hôte `ws.<domaine>` commun à tous les espaces | Refusé (orchestrateur). Une page de l'espace A peut appeler `/w/B/` avec le cookie de B si la victime a ouvert B dans l'heure : c'est un mouvement latéral entre espaces |
| A3 | **Un hôte par espace**, `<id>.ws.<domaine>` | **Retenu** : une origine par espace, ni celle de la console ni celle d'un autre espace |

## Décision

**Option A, hôte A3.**

1. **Objets** créés dans `graal-run` : une NetworkPolicy, un Deployment et un Service, rien
   d'autre. Pas de ServiceAccount dédié (le pod tourne sous `graal-runner`, avec
   `automountServiceAccountToken: false`), pas de RoleBinding, pas de Secret, pas d'Ingress, pas de
   ConfigMap, pas de sidecar. Les pods respectent la PSA restricted et leurs `emptyDir` sont
   bornés (10 Gi et 1 Gi). Les labels, l'environnement et l'affinité fournis par l'utilisateur ne
   sont pas rendus.
2. **Hôte** : `https://<id>.<platform.workspace.domain>/` (dev : `<id>.ws.dev.graal.systems`). Les
   id sont des UUID, donc des labels DNS valides. Un VirtualServer wildcard, avec l'hôte entre
   guillemets comme l'exige NGINX, route tout l'hôte vers graal-api. Le certificat wildcard est
   émis par l'Issuer DNS-01 du locataire. `public_url` vaut cette adresse : le contrat ne change
   pas. Sur l'hôte d'un espace, graal-api ne sert QUE le relais, jamais ses propres routes.
3. **Ouverture**, en deux temps :
   - sur l'hôte de l'application, `POST /api/w/<id>/_session` (jeton Bearer, `X-Tenant`) vérifie
     `/workspace/edit` (Owner, Contributor ; Reader refusé : ouvrir un espace, c'est y exécuter du
     code). Il rend l'adresse `https://<id>.<domaine>/_graal/open?ticket=…`, avec un ticket signé, à
     usage unique, valable 60 s. Aucun cookie n'est posé sur l'origine de la console ;
   - sur l'hôte de l'espace, `/_graal/open` consomme le ticket. Il pose le cookie `__Host-graal_ws`
     (host-only par son préfixe, `HttpOnly`, `Secure`, `SameSite=Strict`, 1 h) et redirige vers `/`, avec
     `Referrer-Policy: no-referrer`.

   Sans cookie valide pour CET espace : 401, et l'espace n'est pas joint. Un ticket rejoué, expiré
   ou présenté sur un autre hôte : 401.
4. **Identifiant de l'outil**, dérivé et jamais stocké : `HMAC-SHA256(clé, "tool:<type>:<id>")`.
   L'image est tirée par digest (`repo:tag@sha256:…`, ADR 0030) ; un tag seul est refusé.
   - Jupyter : `JUPYTER_TOKEN` (variable, pas argument) ; graal-api ajoute
     `Authorization: token <dérivé>`. Jamais de jeton vide.
   - code-server : `--auth password` avec `HASHED_PASSWORD=<dérivé>` (méthode SHA256 de
     code-server) ; graal-api ajoute le cookie `code-server-session=<dérivé>`. Jamais
     `--auth none`.

   - RStudio (v1.1, 2026-10-02) : l'édition libre n'a ni jeton ni en-tête d'authentification. Jamais
     `--auth-none` : `rserver` exige une connexion par formulaire, vérifiée par `graal-auth-helper`
     (`--auth-pam-helper-path`). Il n'admet que l'utilisateur du conteneur avec
     `GRAAL_TOOL_CREDENTIAL` = l'identifiant dérivé ; sans lui, l'image refuse de démarrer.
     graal-api ouvre la session à la place du navigateur au moment de l'échange du ticket
     (`/auth-sign-in` pour le jeton CSRF, puis `/auth-do-sign-in`). Il rend ensuite les cookies de
     RStudio, sans `Domain`, sur l'hôte de l'espace ; ils sont relayés en liste blanche. Un échec de
     connexion répond 502, sans aucun cookie. Avant de se connecter, graal-api vérifie que RStudio
     EXIGE une connexion (`GET /` sans session → `auth-sign-in`) : une image antérieure, en
     `--auth-none`, n'est jamais ouverte. La page de connexion de RStudio n'est jamais relayée :
     401 « rouvrir depuis la console », pour qu'aucun mot de passe n'y soit tapé. L'identifiant
     passe dans un fichier (umask 077) puis sort de l'environnement : la session R ne l'hérite pas.
     Le script de démarrage refuse toute option `--auth-*`. Résidu accepté : les cookies de
     RStudio peuvent être posés au domaine parent par un espace voisin (même famille que le résidu
     du domaine partagé). Au pire, c'est un déni de service sur la session RStudio : `user-id` est
     signé par une clé propre au pod.

   - Grafana, Superset, Metabase, Zeppelin (v1.2, 2026-10-19). Un conteneur Harbor chacun (images
     signées de `runtime-images/`), réglé pour écouter sur **8080** (seul port ouvert par l'infra avec
     4180, 8888 et 8787). Le relais vérifie à l'échange du ticket que l'outil REFUSE sans identifiant et
     l'accepte avec ; sinon 502, aucun cookie. Les pages de connexion ne sont jamais relayées (401
     « rouvrir depuis la console »), et `WWW-Authenticate` est retiré des réponses.
     - Grafana : authentification basique seule, compte `graal`, mot de passe = l'identifiant dérivé
       (`GF_SECURITY_ADMIN_PASSWORD`) ; graal-api ajoute `Authorization: Basic …`. Ni anonyme, ni
       inscription, ni JWT, ni `auth.proxy` (sa liste blanche se lie à une ADRESSE, celle des pods de
       graal-api change ; un en-tête d'utilisateur forgé depuis un autre pod de `graal-run` passerait).
       Aucun cookie de Grafana relayé. `/login` jamais relayé.
     - Superset : `AUTH_REMOTE_USER` de l'image, mais l'en-tête `X-Graal-User` n'est cru qu'avec
       `X-Graal-Tool-Credential` = l'identifiant dérivé (comparaison en temps constant, middleware WSGI
       écrit au démarrage dans `/tmp`, `SUPERSET_CONFIG_PATH`) ; sans identifiant, refus de démarrer.
       graal-api ouvre la session à l'échange du ticket (`/login/`, puis `/api/v1/me/` = 200) et rend
       le cookie `session` de Flask (`Secure`), seul cookie relayé. Les deux en-têtes du navigateur
       sont retirés.
     - Metabase : l'OSS n'a ni en-tête d'identité ni SSO (payant). Compte local
       `graal@workspace.invalid`, mot de passe = l'identifiant dérivé, AMORCÉ par graal-api à la
       première ouverture (`/api/setup`) puis connexion (`/api/session`) à chaque échange de ticket ;
       cookies `metabase.*` seuls relayés. L'identifiant n'est jamais dans le pod. Résidu : avant le
       premier amorçage, quiconque joint le pod peut l'amorcer (le jeton d'amorçage est public chez
       Metabase) ; la NetworkPolicy de l'espace ne l'ouvre qu'à graal-api, et un Metabase amorcé
       par un autre refuse la connexion de graal-api (502, jamais ouvert).
     - Zeppelin : Shiro `authcBasic`, un utilisateur `graal` = l'identifiant dérivé (`shiro.ini` écrit
       au démarrage, umask 077, l'identifiant sort ensuite de l'environnement des interpréteurs) ;
       graal-api ajoute `Authorization: Basic …`. L'image réécrit tout `bind()` sur 0.0.0.0 vers la
       boucle locale : le serveur écoute sur l'IP du pod. Le WebSocket `/ws` n'est pas sous Shiro :
       il exige le ticket de Zeppelin, que seule l'API authentifiée délivre (vérifié : anonyme refusé,
       mauvais ticket → `SESSION_LOGOUT`), et l'origine de l'espace (`ZEPPELIN_ALLOWED_ORIGINS`).
       Les pages statiques (coquille de l'application) sont servies sans authentification.

     Vérifié le 2026-10-19 en local (docker, images Harbor par digest, aucun cluster) : sans
     identifiant ou avec un mauvais, 401 (Grafana, Superset, Zeppelin, Metabase) ; avec, 200.

   Vérifié sur les images `graal-runtime/*` le 2026-10-02 : sans identifiant ou avec un mauvais,
   on obtient 403 (Jupyter) ou une redirection vers `/login` (code-server) ; avec l'identifiant
   dérivé, 200.
5. **Relais** :
   - l'hôte se lit dans l'en-tête `Host` BRUT, celui que NGINX a fait correspondre au VirtualServer,
     jamais dans l'URI que `ForwardedHeaderTransformer` réécrit d'après des `Forwarded` forgeables.
     Tout hôte sous le domaine des espaces qui n'est pas un espace (`a.b.<domaine>`, label invalide)
     répond 404. Relais coupé, la chaîne de sécurité refuse tout le domaine des espaces ;
   - le cookie de graal, l'`Authorization`, `X-Tenant` et les `X-Forwarded-*` du navigateur ne
     sont jamais transmis. Seuls les cookies de l'outil passent (`_xsrf`, `username-*` pour
     Jupyter ; `vscode-*` pour code-server) ;
   - `Host` est forcé à l'hôte public de l'espace ; `Origin` n'est transmise que si c'est déjà la
     sienne ;
   - **CSRF** : une écriture (méthode autre que GET, HEAD ou OPTIONS) exige
     `Sec-Fetch-Site: same-origin` et, si présente, l'`Origin` de l'espace. Sinon : 403. L'outil se
     croit authentifié par jeton, puisque graal-api l'injecte, et saute son propre contrôle XSRF ;
     `SameSite` ne sépare pas les espaces, qui sont du même site ;
   - les réponses perdent les en-têtes hop-by-hop et `Access-Control-*` ; un `Set-Cookie` perd son
     `Domain`, un cookie nommé comme celui de graal est retiré, et les `X-Accel-*` (interprétés
     par NGINX) sont supprimés ;
   - un WebSocket n'est accepté que de l'origine de l'espace, et il est fermé à l'expiration de la
     session.
6. **Clé** : `WORKSPACE_SESSION_KEY` au coffre → `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`,
   d'au moins 16 octets (32 recommandés). Un usage par préfixe (`tool:`, `ticket:`, `session:`).
   Absente, trop courte, ou sans domaine configuré : **501 `feature_disabled`**, comme une clé
   d'image vide.
7. **Réseau** : la NetworkPolicy de l'espace est celle d'un run (`RunNetworkPolicies`), avec
   l'espace pour sélecteur. L'entrée n'est ouverte qu'aux pods de graal-api
   (`graal.run.network-policy.platform-api-labels`, défaut `app=graal-api`). L'egress est celle
   d'un run : DNS, plateforme, et les CIDR S3/RGW (un notebook lit les données de la démo comme un
   job).
8. **Durée** : le WebSocket relayé passe par un VirtualServer dont le `read-timeout` vaut
   `api.ingress.longPollTimeout` (3600 s), comme l'API.
9. **Portée du droit** : par espace de travail, pas par projet. Un espace n'a pas de `project_id`,
   ni au contrat ni en base. Deux refus sont garantis : l'utilisateur sans `/workspace/edit` sur
   **cet** espace, et l'utilisateur d'un autre locataire. Le rattachement au projet est la dette 41
   de `backend/CLAUDE.md`.

## Conséquences

- **Révocation** : un droit retiré prend effet à l'expiration du cookie, au plus 1 h, WebSocket
  compris.
- **Tickets** : la mémoire des tickets consommés est locale au processus. Avec plusieurs
  répliques de graal-api, un ticket pourrait être rejoué une fois par réplique pendant ses 60 s.
  Dev tourne avec une réplique. À reprendre (état partagé) avant de passer à plusieurs.
- **Charge** : tout le trafic des espaces passe par graal-api. Il suffit pour quelques dizaines
  d'espaces ; au-delà, on extraira le relais dans un composant dédié, sans changer la forme.
- **Dette datée (2026-10-02) — rotation de l'identifiant dérivé** : il vaut pour toute la vie de
  l'espace. Il est lisible dans la spec du Deployment (`get deployments` sur `graal-run`, réservé
  au SA graal-api) et, depuis le terminal de l'espace, par quiconque l'a ouvert. Il ne sert qu'avec
  un accès réseau au pod. La NetworkPolicy ferme cet accès, à condition que la baseline de
  `graal-run` cesse d'ouvrir l'intra-namespace (ADR 0019, PR infra #790/#798 : pas encore effectif
  sur dev). À faire : une génération stockée dans la dérivation, renouvelée à chaque retrait de
  droit et à chaque redémarrage.
- **Résidu (2026-10-02) : domaine enregistrable partagé.** `*.ws.dev.graal.systems` partage le
  domaine enregistrable de la console et de Keycloak. Le code d'un espace peut donc poser des
  cookies au domaine parent (`graal.systems`). Le préfixe `__Host-` empêche de forger celui de
  graal, et les cookies relayés vers l'outil sont en liste blanche. En revanche, un cookie de
  Keycloak ou de la console peut être masqué (déni de service, fixation sur un cookie sans
  `__Host-`). La parade complète est un domaine enregistrable dédié aux espaces, idéalement
  inscrit à la Public Suffix List (comme `githubusercontent.com`). C'est une décision
  d'architecture, à prendre avant la prod.
- **Prérequis hors git** : le DNS wildcard `*.ws.<hostPrefix><domaine>` vers l'ingress, et
  `WORKSPACE_SESSION_KEY` au coffre.
- Les autres types (sas-studio, livecoding…) restent en 501 : leur gabarit sera repris sur ce modèle
  quand ils seront demandés. Grafana, Superset, Metabase et Zeppelin le sont depuis le 2026-10-19
  (§4, v1.2).
- Les règles 8 et 9 de `backend/CLAUDE.md` n'ont plus d'exception pour les espaces de travail.
