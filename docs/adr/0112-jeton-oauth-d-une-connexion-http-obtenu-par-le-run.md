# ADR 0112 — Le jeton OAuth d'une connexion `http` est obtenu par le run, dans un init-container de la plateforme

**Date** : 2026-11-05 · **Statut** : proposée (demande du 2026-11-05 : « les jobs liés doivent recevoir un jeton porteur
valide sans que les identifiants du client soient jamais dans le job ») · **Complète** :
[ADR 0109](0109-les-jobs-lient-leurs-connexions.md) (connexions liées : ferme le premier point de « Ce qui reste »),
[ADR 0071](0071-connexions-de-donnees-d-un-projet.md) (connexions d'un projet, test par un run éphémère) ·
**Modèle** : [ADR 0105](0105-graal-porte-de-sortie-d-hadoop.md) (la keytab ne quitte pas l'init-container `kinit`) ·
**Ne touche pas** : les modes `none`, `bearer`, `basic`, `header` ; les autres familles de connexion.

## Contexte

Une connexion `http` ne sait porter qu'un en-tête ou un jeton statique. Les API qu'interrogent les jobs d'client360
(Microsoft Graph, Google Analytics) exigent un jeton OAuth 2.0 de courte durée, obtenu :

- chez **Microsoft Entra** par `client_credentials` (RFC 6749 §4.4) :
  `POST https://login.microsoftonline.com/<tenant>/oauth2/v2.0/token`, `client_id`, `client_secret`,
  `scope=https://graph.microsoft.com/.default` ;
- chez **Google** par un compte de service : une assertion JWT signée RS256 avec la clé privée du compte, échangée
  (RFC 7523, `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`) à `https://oauth2.googleapis.com/token`.

Aujourd'hui ces jobs recopient le secret client ou la clé dans leurs propres secrets et font l'échange eux-mêmes : le
code de l'utilisateur détient l'identifiant durable. graal-api, lui, n'a **pas de sortie Internet générique** en dev et
en prod (mesuré le 2026-11-04, d'où le test des connexions par un run éphémère) : il ne peut pas obtenir le jeton.

## Décision

1. **Contrat (additif).** Deux valeurs de `auth_type` : `oauth2-client-credentials` et `oauth2-jwt-bearer`. Quatre
   champs de `DataConnection`, `NON_EMPTY`, propres à ces deux modes (effacés sinon) :
   - `token_url` (obligatoire) : `https://hôte[:port]/chemin`, sans requête, sans fragment, sans identifiant ;
   - `client_id` : l'identifiant du client (`client_credentials`, obligatoire) ; l'émetteur `iss` de l'assertion
     (`jwt-bearer`, l'adresse du compte de service), facultatif si le secret est une clé JSON Google (son
     `client_email`) ;
   - `scope` : portées séparées par une espace (RFC 6749 §3.3) ; facultatif pour `client_credentials`, obligatoire pour
     `jwt-bearer` (Google l'exige) ;
   - `token_subject` (`jwt-bearer` seulement, facultatif) : le `sub` de l'assertion (délégation à l'échelle du domaine).

   Colonnes additives de `s_system.data_connection` ; `auth_type` passe de 16 à 32 caractères.

2. **Le secret** (`secret_id`, comme toute connexion) : le secret client (`client_credentials`) ; la clé du compte de
   service (`jwt-bearer`) — le fichier JSON que Google remet (`private_key`, `client_email`, `private_key_id`), ou une
   clé PEM PKCS#8 seule (alors `client_id` est exigé). RSA de 2048 bits au moins. **Le secret lie les DEUX hôtes où
   partent ce qu'il protège** (labels immuables, forme `hôte:port` canonique, contrôlés à la création de la connexion,
   à chaque test — direct ou par un run — et à chaque lancement d'un run lié) :
   - `lowcode-host` = la destination de `token_url` (`hôte:443`), où part le secret client ou l'assertion ;
   - `lowcode-api-host` = la destination de `base_url`, où part le **jeton** obtenu (revue du 2026-11-05).
   Sans le premier, qui modifie la connexion changerait `token_url` et ferait envoyer le secret client ailleurs ; sans le
   second, il changerait `base_url` (sans lire le secret) et un tiers qui lance le test ou le job enverrait le jeton
   porteur vers un hôte de son choix. `base_url` est en `https` dans ces deux modes (le jeton ne part jamais en clair).

3. **Le jeton d'un run lié** (`connection_bindings`, ADR 0109) **est obtenu par le run, jamais par graal-api.** Un
   init-container de la plateforme, `connection-token` (image `toolbox` : bash, curl, jq), lit ce qu'il doit envoyer par
   `secretKeyRef` du Secret du run (clé `token.<P>`, préfixe distinct de `binding.` : la liste des variables du conteneur
   principal ne la cite jamais), fait **un** `POST` par liaison (`--proto =https`, TLS 1.2+, 10 s de connexion, 30 s en
   tout, réponse ≤ 1 Mio, trois tentatives sur une panne réseau, un 429 ou un 5xx), et écrit dans un `emptyDir` **en
   mémoire** (1 Mio) : `<P>_TOKEN`, `<P>_AUTH_HEADER` (`Bearer <jeton>`), `<P>_TOKEN_EXPIRES_AT` (epoch, si
   `expires_in`). Le conteneur principal monte ce volume **en lecture seule** sous `/var/run/graal-connection-tokens`.
   - Variables : en clair `<P>_TYPE`, `_ROLE`, `_BASE_URL`, `_URL` (même valeur, 2026-11-06), `_AUTH_HEADER_NAME=Authorization`, `_TOKEN_URL`,
     `_CLIENT_ID`, `_SCOPE`, `_TOKEN_FILE` et `_AUTH_HEADER_FILE` (les chemins) ; **`<P>_TOKEN`, `<P>_AUTH_HEADER` et
     `<P>_TOKEN_EXPIRES_AT` sont exportés depuis les fichiers** par le fragment `secrets.env.sh.ftl`, que les `run.sh` de
     la plateforme (python, bash, dbt, dlt, JVM, spark…) et la `command` d'un job docker exécutent déjà. Un job docker
     SANS `command` (entrée de l'image) lit les fichiers.
   - Le script est FIXE, sans `set -x` ; il n'imprime jamais le corps, le jeton ni le secret : en cas d'échec, le nom de
     la liaison, le statut HTTP et le code d'erreur OAuth (`invalid_client`, filtré `[a-z_]`). Un échec fait échouer le
     run avant le conteneur principal. Le jeton est contrôlé (`token_type` porteur, caractères de RFC 6750).
   - **Le secret client et l'assertion n'atteignent jamais le conteneur principal** ; aucun autre init-container ne les
     voit (`TemplateComplianceTest#connectionTokenSecretStaysInTheTokenInitContainer`).

4. **L'assertion JWT est signée par graal-api au lancement** (RS256, `aud` = `token_url`, `iss`, `scope`, `sub`,
   `iat` = maintenant, `exp` = `iat` + 3600 — le plafond de Google —, `kid` = `private_key_id`). C'est elle, et non la
   clé, qui va au Secret du run. Raisons : la clé privée est l'identifiant le plus durable du client, elle ne quitte plus
   graal-api ; `toolbox` n'a pas l'outil `openssl` et la bibliothèque standard de Python ne signe pas en RSA. Ce n'est
   pas le « jeton calculé par graal-api » que l'ADR 0109 écarte : graal-api n'appelle pas le fournisseur et n'émet aucun
   jeton, il signe la preuve du client (RFC 7523 §3), sans réseau. **Prix** : le pod doit démarrer moins d'une heure
   après le lancement ; au-delà, le fournisseur répond `invalid_grant` et le run échoue en le nommant.

5. **Sortie réseau** : l'hôte de `token_url` est ouvert comme celui de `base_url` (`RunConnections`) — nom exact en
   443/TCP par la CiliumNetworkPolicy du run, ou règle de service s'il est dans le cluster. Ni IP, ni joker, ni autre
   port (400 `RUN_CONNECTION_INVALID` au lancement).

6. **Droits** : ceux de l'ADR 0109, sans exception. L'IDENTITÉ du job porte `/secret/read` sur le secret, qui porte
   `graal.systems/project` = le projet du job, `lowcode-host` = l'hôte de `token_url` et `lowcode-api-host` = l'hôte de
   `base_url` ; sinon 400
   `RUN_CONNECTION_INVALID` qui nomme le droit et les labels. Vers une infrastructure non fiable : 400
   `INFRASTRUCTURE_NOT_TRUSTED` ; vers un device : refus. Job continu, construction d'image : refus (inchangé).

7. **Le test d'une connexion** (`POST …/connections/{id}/test`) obtient un jeton puis fait son `GET` avec lui :
   - par un run éphémère (dev, prod) : la sonde de la plateforme (`graal_probe_http.py`) reçoit le secret client ou
     l'assertion signée par `GRAAL_PROBE_SECRET` (comme aujourd'hui), poste au `token_url`, puis interroge `base_url`.
     La ligne `GRAAL_PROBE` gagne `token_status` (entier) et l'erreur `token` (liste fermée) ; le message reste fixe,
     recalculé par graal-api (« token endpoint refused the credentials: HTTP 401 », « token endpoint unreachable … ») ;
   - en appel direct (`graal.connections.test-in-run.enabled=false`, k3d, sur site) : graal-api fait le même échange
     pour le test et l'inspection — ce ne sont pas des runs —, l'hôte de `token_url` passant la même politique de
     destination que `base_url`.

## Alternatives écartées

- **Le secret client ou la clé dans le conteneur principal** (proposition de l'ADR 0109, « le run échange lui-même ») :
  le code de l'utilisateur détiendrait l'identifiant durable ; il ne reçoit ici qu'un jeton de courte durée.
- **La clé privée dans l'init-container**, signée par `openssl` : une image à reconstruire avant tout usage, et la clé
  dans etcd pour la vie du Job, là où une assertion d'une heure suffit.
- **graal-api obtient le jeton et le remet au run** : pas de sortie Internet en dev et prod, et graal-api deviendrait
  un client de chaque fournisseur d'identité de chaque locataire.
- **Un sidecar qui renouvelle le jeton** : un Job dont un conteneur ne termine jamais ne passe jamais `Complete`
  (le défaut du `reaper`, dette S6) ; un sidecar natif (`restartPolicy: Always` des init-containers) reste possible,
  voir « Ce qui reste ».
- **`lowcode-host` = destination de `base_url`** : voir 2.

## Sécurité

- Le secret client et l'assertion ne sont que dans le Secret du run (`ownerReference` vers le Job, ADR 0025) et
  l'environnement de `connection-token` ; le jeton, que le code du job doit recevoir, vit dans un volume en mémoire qui
  disparaît avec le pod. Rien dans le Job rendu, une ConfigMap ou un journal.
- **Aucune valeur d'une liaison n'est développée par Kubernetes** (revue du 2026-11-05) : `$(NOM)` dans un `value`
  lit une variable DÉJÀ déclarée du conteneur. Dans `connection-token`, toutes les valeurs en clair (URL, client, portée)
  précèdent toutes les preuves (`GRAAL_OAUTH_<n>_PROOF`) ; dans le conteneur principal, les valeurs en clair des liaisons
  précèdent toute variable lue d'un Secret ; et chacune est échappée au rendu (`$` → `$$`, rendue littérale), défense
  indépendante de la validation. Sans cela, une portée `$(GRAAL_OAUTH_0_PROOF)` sur une liaison B (point de jeton de son
  auteur) recevait le secret client de la liaison A (`TemplateComplianceTest#bindingValuesNeverExpandAnotherVariable`).
- L'émetteur lu dans une clé JSON (`client_email`) suit la forme de `client_id` ; `curl` part avec `-q` (aucun
  `~/.curlrc`) et `--globoff`.
- Ce que le job reçoit est borné par le fournisseur (portées, durée ~1 h) : la frontière reste celle de l'ADR 0109,
  « qui édite un job portant l'identité X obtient ce que X lit » — ici un jeton, plus le secret.
- `backend/CLAUDE.md`, règle 9 : exception écrite et bornée.

## Ce qui reste

- **Pas de renouvellement** : un jeton Entra vit 60 à 90 min, un jeton Google 1 h. Un run plus long doit le savoir
  (`<P>_TOKEN_EXPIRES_AT`). Piste : un init-container natif `restartPolicy: Always` qui réécrit les fichiers.
- Méthodes d'authentification du client non prises en charge : `client_secret_basic`, `private_key_jwt`, mTLS ;
  paramètre `audience` (Auth0) ; clés autres que RSA.
- Étapes `http` des workflows (`WorkflowHttp`, appel PAR graal-api) : une connexion de ces deux modes y est refusée en le
  nommant. Low-code : non concerné (il lit des secrets, pas des connexions `http`).
- Console : saisie des quatre champs et du label `lowcode-host` du secret (= hôte de `token_url`).
- Sonde DIRECTE (k3d, sur site) : l'hôte de `token_url` est contrôlé par la politique de destination puis résolu une
  seconde fois par le client HTTP (rebinding DNS possible entre les deux) — défaut préexistant de `HttpConnectionProbe`,
  que `WorkflowHttp` ferme en épinglant l'adresse contrôlée ; à reprendre de même.
- **Non vérifié** : un vrai Entra, un vrai Google (seul un faux serveur OAuth local a répondu), k3d, dev, prod.

## Tests

- `OAuthTokensTest` : assertion RS256 vérifiée par la clé publique (en-tête, `kid`, revendications, `exp` = `iat` +
  3600), clé JSON Google et PEM PKCS#8, refus sans la valeur (clé illisible, RSA < 2048, émetteur divergent ou absent).
- `HttpConnectionProbeOAuthTest` : échange RÉEL des deux modes par la sonde directe contre un faux fournisseur OAuth
  HTTPS local (`app.testing.FakeOAuthServer`, `HttpsServer` du JDK, qui VÉRIFIE l'assertion avec la clé publique), puis
  GET de l'API avec le jeton ; refus nommé par son statut ; hôte de `token_url` soumis à la politique de destination.
- `DataConnectionsOAuthTest` : forme des champs, effacement hors mode, secret lié à l'hôte de `token_url` (et refusé
  lié à `base_url`).
- `ConnectionBindingsTest` (cinq cas OAuth) : variables en clair seulement, clé `token.<P>`, assertion signée au
  lancement et vérifiée, refus sans `/secret/read` ou secret lié ailleurs, noms réservés face à `options.env`.
- `RunConnectionsTest#oauthTokenEndpointIsOpened` : FQDN du point de jeton, ou règle de service du cluster.
- `TemplateComplianceTest#bindingValuesNeverExpandAnotherVariable` : deux liaisons, portée `$(GRAAL_OAUTH_0_PROOF)` sur
  la seconde : preuves déclarées après toutes les valeurs, valeurs échappées en `$$`, dans l'init et le conteneur principal.
- `DataConnectionsOAuthTest#secretBoundToTheTokenHost`, `ConnectionBindingsTest#oauthSecretMustBeBoundToTheTokenHost` :
  secret sans `lowcode-api-host`, ou lié à un autre hôte d'API (`base_url` déplacée) → refus.
- `TemplateComplianceTest#connectionTokenSecretStaysInTheTokenInitContainer` : le secret ne quitte pas
  `connection-token`, le conteneur principal monte le volume en lecture seule, PSA restricted.
- `ConnectionTokenScriptTest` : le script de l'init-container EXTRAIT du Job rendu, joué en bash (curl, jq) contre deux
  faux fournisseurs HTTPS (`CURL_CA_BUNDLE`) : les deux modes, assertion vérifiée côté serveur, fichiers 0440, une
  panne 503 reprise, un refus nommé (`HTTP 401 (invalid_client)`) sans le secret ni le corps ; puis le fragment
  `secrets.env.sh.ftl`, en bash ET en sh, exporte `<P>_TOKEN`, `<P>_AUTH_HEADER`, `<P>_TOKEN_EXPIRES_AT`.
- `ConnectionTestRunsTest#oauth` et `test_graal_probe_http.py` (hors Maven, point de jeton HTTPS local) : la sonde en
  run (jeton puis GET, refus `token` + `token_status`, ni secret ni corps imprimés).
- Goldens : les 39 `run.sh` qui incluent `secrets.env.sh.ftl` régénérés (le seul ajout est l'export des jetons).
