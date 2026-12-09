# ADR 0113 — Le Trino du locataire : le plus ancien Trino dédié en marche, branché sur Polaris sous un principal propre

**Date** : 2026-11-07 · **Statut** : proposée · **Portée** : backend (lot 2 de l'[ADR 0104](0104-plus-de-trino-de-la-plateforme.md)) ·
**Complète** : [ADR 0087](0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md) (Polaris maître du catalogue), [ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) (moteurs dédiés).

## Contexte

Le lot 1 de l'ADR 0104 a retiré la création du Trino de la plateforme. Il faut un moteur qui serve le lac du locataire
(éditeur SQL, sortie `table` des jobs SQL, aperçu du catalogue, assistant IA) et que ce moteur ne puisse lire et écrire
que dans le namespace `t_<locataire>`.

## Décision

1. **« Le Trino du locataire »** est le plus ancien Trino DÉDIÉ (pas un Starburst) à l'état `running` du locataire
   (`DataWarehouseManager#findTenantTrino`). Sans lui : 501 `catalog.preview` (aperçu, bornes), 400 nommé pour `output=table`,
   erreur nommée pour l'assistant ; l'éditeur SQL garde les schémas de la plateforme existants jusqu'au lot 3.
2. **Un principal Polaris par entrepôt** (`<locataire>~engine-<id>`), créé à la création et au démarrage, supprimé avec
   l'entrepôt, porteur des seuls droits `/catalog/read` et `/catalog/edit` sur `t_<locataire>` (jamais CATALOG_MANAGE_CONTENT).
   Les identifiants S3 sont vendus par table par Polaris (STS).
3. **Authentification du moteur** : `client_credentials` auprès de l'émetteur OIDC de graal-api. Le secret n'est plus un HMAC
   déterministe jamais tourné (revue du 2026-11-07, point 4) : il se dérive par **HKDF-SHA256** (étiquette `engine-secret`,
   jamais la clé privée brute) du couple (locataire, entrepôt) ET d'une **génération** stockée sur la ligne de l'entrepôt
   (`s_system.datawarehouse.engine_secret_generation`, changelog additif). Au `start` d'un moteur ARRÊTÉ, la génération monte,
   le Secret du moteur est réécrit (patch) : l'ancien secret est refusé dès le retour (401). Jamais dans un manifeste
   (Secret lu par `secretKeyRef`). Entrepôt supprimé : 403 à l'émission, jeton déjà émis refusé par le relais, rôles du
   principal orphelin retirés par la réconciliation. Le relais n'accepte le jeton du moteur que pour SON locataire.
4. **Écriture** (`CREATE TABLE AS` d'un job SQL) : compte `graal_writer` du moteur, dont les règles de fichier bornent
   l'écriture au schéma `t_<locataire>`.
5. **Réseau** : sortie du moteur = relais graal-api + RGW en `/32`, plus DNS et intra-moteur existants, rien d'autre.

## Conséquences

- Tourner la clé de signature invalide les secrets des moteurs : arrêter puis redémarrer les moteurs (le démarrage réécrit le Secret).
- Limites assumées (au 2026-11-07 ; les deux premières levées le 2026-11-10, voir « Suites faites ») : un moteur EN MARCHE
  n'est pas tourné (seul un moteur arrêté l'est) ; le mot de passe du compte `graal_writer` (dérivé sans génération) et
  `password.db` ne sont pas réécrits ; le droit du lanceur sur le lac est contrôlé à `checkDefinition` et `prepare`, pas à
  `start` (qui s'exécute en `runAsSystem`).
- Droits : `queryDataWarehouse` sur un moteur branché au lac exige `/catalog/read` de l'appelant ; `output=table` exige
  `/catalog/edit` et `/catalog/read`, `mode=replace` en plus `/catalog/delete`. Le compte `${username}` n'a pas `iceberg` ;
  côté Trino le compte d'écriture n'a que SELECT, INSERT, OWNERSHIP. Côté Polaris, le moteur gardait `read` et `edit`
  (rôles `t_<locataire>__read|edit`, partagés avec les jetons graal) ; depuis le 2026-11-10 il a son rôle propre (suite 1).
- l'infrastructure de l'exploitant : le Role du moteur doit aussi accorder `patch` sur les Secrets (réécriture du secret au démarrage).
- Le moteur doit exister pour que son jeton soit émis (`EngineDirectory`).
- Revue du 2026-11-07 : `graal-api` lit le lac d'un moteur dédié sous un compte INTERNE `graal_reader` (mot de passe dérivé comme
  `graal_writer`, jamais rendu, SELECT seul sur `iceberg` / `t_<locataire>`), uniquement APRÈS le contrôle `/catalog/read` de l'appelant ;
  l'aperçu d'une table du lac (`allowsPreview`) suit la même règle. Le jeton du moteur porte la revendication `graal_gen` (génération
  du secret) : le relais refuse un jeton d'une génération périmée. Le point de jeton répond 401 uniforme (locataire ou entrepôt absent,
  secret faux) : aucun oracle d'énumération. Un run SQL fige l'entrepôt validé par `prepare` et `start` le relit par identifiant.
- Les moteurs DÉJÀ déployés doivent être RECRÉÉS : leur `password.db` et leurs règles n'ont pas le compte `graal_reader`, la lecture du lac
  y échouerait jusque-là.
- l'infrastructure de l'exploitant : le Role du moteur accorde `patch` sur les Secrets (réécriture du secret au démarrage et à la rotation) ; à porter dans la PR infra.
- Côté infrastructure de l'exploitant : Role du moteur, quota et egress (relais + RGW) à décrire dans une PR séparée.

### Suites faites le 2026-11-10 (code et tests ; rien de prouvé en réel)

1. **Rôle Polaris propre au moteur** (fait). Le principal `<locataire>~engine-<id>` porte son SEUL rôle
   `t_<locataire>__engine-<id>` (rôle de principal et rôle de catalogue du même nom) : `NAMESPACE_LIST`,
   `NAMESPACE_READ_PROPERTIES`, `TABLE_READ_DATA`, `TABLE_CREATE`, `TABLE_WRITE_DATA` (le CTAS de `output=table`) et
   `TABLE_DROP` (`mode=replace`), tous sur `t_<locataire>`, aucun sur le catalogue, ni `NAMESPACE_CREATE`, ni
   `CATALOG_MANAGE_CONTENT`. Créé (ou réparé, droits exacts) à la création, au démarrage et à l'émission d'un jeton ;
   supprimé avec l'entrepôt ; la réconciliation le répare pour un entrepôt existant, le supprime pour un entrepôt disparu
   (orphelins) ou un locataire disparu, et retire tout porteur posé hors de graal. Les rôles `t_<locataire>__read|edit`
   restent aux jetons de graal : un moteur d'avant les perd à la réconciliation (après avoir reçu le sien) ou à son
   prochain jeton. Le contrôle de `/catalog/edit` et `/catalog/delete` du LANCEUR reste fait par graal-api.
2. **Rotation de `graal_writer`, `graal_reader` et `password.db`** (fait). Les deux mots de passe se dérivent de
   `engine_secret_generation` (HKDF, comme le secret du moteur ; la génération 0 garde la dérivation d'avant, un moteur
   jamais tourné reste valable). Le `start` d'un moteur arrêté réécrit le Secret entier : `iceberg-credential` et
   `password.db` reconstruit (`graal_ro` depuis le mot de passe scellé, ouvert AVANT de monter la génération : un coffre
   muet ne fait rien monter). Ordre côté graal-api : la génération est relue en base à chaque connexion ; sur un refus
   d'authentification SEUL, graal-api essaie la génération précédente puis la 0 (moteur en cours de redémarrage, ou
   déployé avant cette suite et tourné depuis sans réécriture de `password.db`).
3. **Rotation d'un moteur EN MARCHE** (fait) : `POST /datawarehouses/{id}/rotate`, opération additive, 202,
   `/datawarehouse/edit`, 400 `DATAWAREHOUSE_INVALID` si l'entrepôt n'est pas un Trino dédié ou pas `running`, 501
   `datawarehouse.engine-rotation` si coupée (`GRAAL_DATAWAREHOUSE_MANAGED_ENGINE_ROTATION_ENABLED=false`), 501
   `datawarehouse.trino-iceberg` sans lac servi. Génération montée, Secret réécrit, coordinateur (Recreate) et workers
   (RollingUpdate) redémarrés par l'annotation `kubectl.kubernetes.io/restartedAt` de leur gabarit : `patch` sur les
   Deployments, que le Role accorde déjà (mise à l'échelle). Le client console n'est pas régénéré dans ce lot.

### Ce qui reste

- **Non vérifié en réel** : CTAS sous le rôle propre (sans `NAMESPACE_CREATE` ; Polaris 1.8.0 doit accepter le commit
  d'une table créée avec `TABLE_CREATE` + `TABLE_WRITE_DATA`), `mode=replace` par `TABLE_DROP`, migration d'un moteur de
  dev/prod qui portait les rôles partagés, rotation d'un moteur en marche (fenêtre d'indisponibilité : coordinateur
  Recreate, et entre la montée de la génération et les nouveaux pods le jeton de l'ancien est refusé), refus d'un ancien
  mot de passe par un vrai Trino. Le message de refus d'authentification du client JDBC de Trino (« Authentication
  failed », « Unauthorized ») n'est pas remesuré.
- Une rotation dont le patch du Secret échoue remet la génération à la précédente (2026-11-11) ; un échec du patch des
  Deployments APRÈS la réécriture du Secret laisse le moteur sur ses anciens pods : il faut la rejouer.
- Le droit du lanceur sur le lac reste contrôlé à `checkDefinition` et `prepare`, pas à `start`.
- Revue sécurité du 2026-11-11 (aucun bloquant) :
  - deux `/rotate` simultanés n'étaient pas sérialisés et rien ne bornait leur cadence — **fait le 2026-11-11** : 409
    `DATAWAREHOUSE_ROTATION_IN_PROGRESS` tant que le coordinateur ou les workers ne sont pas déroulés (règle de
    `kubectl rollout status`, ce qui borne aussi la cadence), montée de génération CONDITIONNELLE (`… where
    engine_secret_generation = :attendue` : de deux appels simultanés, le second reçoit 409), et génération remise à la
    précédente si le Secret ne peut pas être réécrit ; le repli sur une génération ancienne se journalise en `warn` ;
  - `/rotate` ne fait pas tourner `graal_ro` (le compte remis à l'utilisateur) ni `shared-secret` / `keystore.pem` : après
    une fuite de `graal_ro`, arrêter et recréer le moteur ;
  - le repli sur la génération 0 ne se voit qu'au journal (`info`) : un moteur d'avant la suite 2 jamais arrêté garde
    ses mots de passe de génération 0 ;
  - collision de `TenantSchemas.of` entre deux locataires (suppression du rôle moteur de l'autre) : écartée, un
    identifiant de locataire est `^[a-z0-9][a-z0-9-]{1,49}$` (`TenantManager.TENANT_ID`), sans `_`, sous 63 caractères.
- Copie front du contrat (`web/packages/api/contract/merged.yaml`) alignée ; aucun écran n'appelle encore `rotateDataWarehouse`.

## Ce qui ferait changer d'avis

Polaris qui vend lui-même des identifiants par principal de service natif ; ou un besoin de plusieurs Trino par locataire
avec des catalogues distincts (le « plus ancien » ne suffirait plus).
