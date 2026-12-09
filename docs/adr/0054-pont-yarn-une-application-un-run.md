# ADR 0054 — Le pont YARN : un client Hadoop stock soumet à graal, une application devient un run

**Date** : 2026-10-11 · **Statut** : acceptée (lot L12 du programme « graal complet »), phases 1 et 2 ·
**Précise** : le dossier `docs/design/bridge-yarn.md` (plan du 27/09, lots 1 à 9) ·
**Liens** : [ADR 0018](0018-graal-orchestre-ses-runs-sans-crd.md), [ADR 0019](0019-une-networkpolicy-par-run.md),
[ADR 0025](0025-un-secret-par-run-possede-par-son-job.md), [ADR 0030](0030-chaine-d-approvisionnement-sbom-scan-bloquant-signature-digest.md).

## Contexte

Le legacy avait un « bridge » qui imitait un ResourceManager : RPC maison, négociation SASL qui répondait
`SUCCESS` d'office, une méthode authentifiée sur douze, une bibliothèque cliente modifiée dont les sources
manquent, et aucune preuve qu'un job soit allé au bout (`bridge-yarn.md` §0, §2.6). Côté graal, le type de pont
`yarn` existait au contrat (`POST /bridges`, `GET /bridges/{id}` qui rend `configuration`) mais rendait des
fichiers pointant vers un RM qui n'existait pas.

Le brief du 10/10 demande qu'un client `apachehadoop` / `apachemapreduce` / Spark-on-YARN soumette à graal
comme à un RM, que les conteneurs deviennent des pods de runs (ADR 0018, sans CRD, PSA restricted), avec pour
preuve un WordCount MapReduce d'un vrai client Hadoop qui finit `SUCCEEDED`.

## Décision

1. **Le transport est celui de Hadoop.** Le composant `yarn-bridge` (`runtime-images/yarn-bridge`, Java 11,
   Hadoop 3.4.3) monte le serveur `YarnRPC` de Hadoop pour `ApplicationClientProtocol` (port 8032) et
   `HSClientProtocol` (10020, historique MapReduce émulé : le client y lit les compteurs à la fin), avec les
   classes protobuf de Hadoop lui-même. Un client Hadoop 3.x **non modifié** s'y connecte avec trois fichiers
   (`core-site.xml`, `yarn-site.xml`, `mapred-site.xml`) et un fichier de jetons, tous rendus par
   `GET /bridges/{id}`. Rien du RPC maison du legacy n'est repris.

2. **Authentification : SASL `TOKEN` seulement, jamais `SIMPLE`.** Le jeton est un jeton Hadoop de genre
   `RM_DELEGATION_TOKEN` (copie `MR_DELEGATION_TOKEN` pour l'historique) dont l'identifiant porte un jeton de
   pont `gyt1.<charge>.<HMAC-SHA256>` émis par graal-api : locataire, pont, projet, identité, échéance, nonce.
   Le mot de passe SASL en dérive (`HMAC(clé, "pw|" + jeton)`). La clé est `YARN_BRIDGE_TOKEN_KEY` (Infisical,
   ≥ 32 octets), partagée par graal-api et le pont ; la faire tourner invalide tous les jetons remis. Une
   connexion sans jeton est refusée dans chaque méthode, avec un message nommé (`AccessControlException`).
   Le pont ne décide rien seul : chaque appel est relayé à graal-api (`/yarn/v1/**`, hors contrat `/api/v1`
   comme `/iceberg/**`), qui revérifie le jeton, relit le pont (type `yarn`, même identité, même projet) et
   agit **sous l'identité du pont**, avec ses seuls droits. Supprimer le pont révoque ses jetons.

3. **Nommer une identité dans un pont exige de pouvoir l'utiliser.** Créer ou modifier un pont `yarn` exige
   `/identity/use` sur l'identité nommée (ou d'être elle) et `/project/edit` sur le projet nommé — sinon
   `/bridge/create` suffirait pour agir sous n'importe quelle identité du locataire. Le fichier de jetons n'est
   rendu qu'à qui peut modifier le pont et utiliser son identité ; un lecteur reçoit la configuration sans jeton.

4. **Une application YARN = un run graal du job du pont, et chaque conteneur YARN = un pod de ce run.**
   À la première soumission, graal-api crée dans le projet du pont un job `yarn-<pont>` (type `bash`, image
   `yarn-bridge` résolue comme toute image de runtime, ADR 0016), puis un run par application. Deux modes,
   choisis par la métadonnée `mode` du pont (défaut `graal.yarn.default-mode` = `distributed`) :
   - **réparti (`distributed`, phase 2)** — le pod principal du run est un **NodeManager émulé** qui reçoit du
     pont le contexte de lancement de l'ApplicationMaster et le lance ; l'ApplicationMaster stock (MRAppMaster,
     ApplicationMaster de Spark) demande ses conteneurs à l'**ordonnanceur émulé** du pont
     (`ApplicationMasterProtocol`, port 8030) ; pour **chaque conteneur demandé**, le pont demande à graal-api un
     pod de plus (`POST /yarn/v1/applications/{id}/containers`, sous l'identité du jeton du client), que
     graal-api crée comme un Job d'un pod (`yarn.container.job.yaml.ftl`) **possédé par le Job principal du run**,
     sous la NetworkPolicy du run, PSA restricted, rootfs figé, identifiants S3 et jeton de NodeManager par le
     Secret du run. Chaque pod démarre un NodeManager émulé (`NodeManagerShim`) qui s'enregistre auprès du pont
     (guichet HTTP, port 8031), sert `ContainerManagementProtocol` (port 8040) et le **service de shuffle
     MapReduce** (`ShuffleHandler` de Hadoop, port 13562), localise les ressources depuis S3A et lance la
     commande comme un NodeManager (`launch_container.sh`, `CONTAINER_ID`, `NM_HOST`, `container_tokens`…) ; il
     reste en vie jusqu'à la fin de l'application (les reducers lisent ses sorties). Aucun CRD, aucun droit
     Kubernetes nouveau (le Role crée déjà des Jobs) ;
   - **local (`local`, phase 1)** — le pod rejoue `job.xml` et `job.jar` en mode local MapReduce (`LocalReplay`),
     un seul pod, comme Spark local (D1). Utile pour les petits jobs ; MapReduce seulement.

   L'état YARN suit le run : `ACCEPTED` tant qu'il tourne (jamais `RUNNING`, qui ferait chercher
   l'ApplicationMaster au client depuis l'extérieur), `FINISHED/SUCCEEDED`, `FAILED`, `KILLED` ;
   `yarn application -kill` tue le run (et ses pods de conteneurs, par leurs labels). Le pod principal sort avec
   l'issue de l'application et publie dans `GRAAL_RUN_RESULTS` les compteurs du job relus dans son historique
   (`.jhist`), que l'historique émulé rend au client.

5. **Les jetons du mode réparti dérivent de la clé du pont, par application.** AMRMToken (ApplicationMaster →
   ordonnanceur) : clé `amrm` du pont, qui ne quitte pas le pont ; NMTokens et jetons de conteneur : clé
   `nmkey|<application>` ; enregistrement d'un NodeManager : jeton `nm|<application>`. graal-api fait la même
   dérivation et met ces deux derniers dans le Secret du run : un pod d'une application n'agit que sur elle, et
   une fuite ne vaut que pour elle. L'environnement du NodeManager (jeton, clé) n'est jamais transmis aux
   conteneurs, sauf les identifiants S3 du bucket.

6. **Stockage : S3A seulement.** Pas de HDFS. Les pods du run reçoivent les clés du bucket du pont par le Secret
   du run (ADR 0025), aux règles du low-code : le bucket porte le label du projet et l'identité a `/bucket/read`
   et `/bucket/edit` dessus. Le client écrit son staging et ses entrées avec **les mêmes clés**, que
   `GET /bridges/{id}` rend dans `configuration["graal-s3.env"]` (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`,
   lues par la chaîne d'identifiants par défaut de S3A) — **amendement du 2026-10-23** : sans lui, un client
   externe n'avait aucun chemin par graal vers le bucket (`GET /secrets/{id}?data` répond 501), et la preuve k3d
   passait par les clés d'administration du seed. Mêmes garde-fous que le fichier de jetons (pouvoir modifier le
   pont et utiliser son identité), plus les règles du low-code ci-dessus : qui reçoit le jeton agit déjà sous
   cette identité, qui a ces clés-là. Jamais dans un XML (`core-site.xml` est recopié dans `job.xml`, écrit dans
   le staging et lu par l'historique) ; aucune clé ne passe par le pont lui-même. Revue de sécurité du
   2026-10-23 : clés rendues à un appelant **utilisateur** seulement (un jeton client, agent ou application,
   reste gouverné requête par requête, ADR 0080) ; chaque remise laisse une ligne `AUDIT pont YARN` (locataire,
   pont, principal, jamais la valeur) ; le type d'un pont n'est plus modifiable (un PATCH `replace /type`
   contournait le contrôle du projet et faisait enregistrer la configuration rendue).

7. **Types : `MAPREDUCE` et `SPARK`.** Spark-on-YARN (`spark-submit --master yarn --deploy-mode cluster`) passe
   par le mode réparti (driver dans l'ApplicationMaster, un pod par exécuteur). L'utilisateur Hadoop du client,
   que le RPC à jeton ne transmet pas, se lit dans le chemin de staging (`…/staging/<user>/.staging/`,
   `…/<user>/.sparkStaging/`). Tout autre type est refusé par un message nommé.

8. **Déploiement et réseau.** Le chart `deploy/graal` porte un Deployment `yarn-bridge` (une réplique,
   `Recreate`, sans jeton de SA, rootfs figé) et un Service `ClusterIP` (8032, 10020, 8030, 8031), sous
   `yarnBridge.enabled`, **à `false` tant que l'image n'a pas de digest publié** (ADR 0030). Les pods des runs
   joignent l'ordonnanceur et le guichet dans le namespace de la plateforme : le chart ajoute 8030 et 8031 à
   `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS` (NetworkPolicy de chaque run) — la baseline du locataire doit, elle,
   laisser entrer `graal-run` dans `graal` sur ces ports (politique réseau de la plateforme hôte). Sans clé, le pont
   écoute et refuse chaque appel ; `/yarn/v1` répond 501 `feature_disabled`.

9. **Exposition hors du cluster, optionnelle.** `yarnBridge.exposure.type` = `NodePort` ou `LoadBalancer` ajoute
   un Service qui expose **le RM et l'historique seulement** (l'ordonnanceur et le guichet restent internes) ;
   `yarnBridge.exposure.externalAddress` est alors l'adresse que rendent les fichiers de configuration et le
   service des jetons (sinon le client ne choisit pas son jeton). Chez l'exploitant, `LoadBalancer` est
   refusé (quota 0) : le chemin est un **TransportServer NGINX** sur un listener dédié, joint par **le VPN de l'exploitant**,
   avec l'endpoint S3 du bucket joignable du poste du client — trois gestes de l'infra (`bridge-yarn.md` §3.6), jamais une exposition
   publique sans décision écrite de Vincent.

## Limites (dites telles quelles)

- ~~L'état des applications vit dans la mémoire du pont~~ — **levée dans le code** (relu le 2026-10-29) : l'état des
  applications réparties est persisté par graal-api (`YarnAppStore`, table `s_system.yarn_application_state`,
  changelog `job-updates-l12-yarn-state`) ; un redémarrage du pont reprend les applications en cours
  (`dev/smoke/sas-yarn/reparti.py`, étape 4). Présence dans l'image déployée (`31fc96ab`, 15/10) **non vérifiée**.
- Un pod par conteneur, sans réutilisation ; la localité des demandes est ignorée ; au plus
  `yarnBridge.maxContainers` conteneurs par application (8 par défaut).
- PySpark sur YARN : l'image `yarn-bridge` embarque Python 3.11 et `dev/smoke/sas-yarn/reparti.py` (étape 3) lance
  `pi.py` en mode cluster (relu le 2026-10-29, non rejoué) ; seuls Hadoop 3.4.3 côté client MapReduce et Spark 3.5.9
  côté client Spark sont prouvés — les versions des distributions (CDP, ODP) relèvent du lot H12 de
  l'[ADR 0105](0105-graal-porte-de-sortie-d-hadoop.md).
- ~~Les pods de conteneurs ne sont pas facturés à part (le run l'est) ; les quotas de run ne bornent que le pod
  principal.~~ Depuis l'[ADR 0105](0105-graal-porte-de-sortie-d-hadoop.md) (lot H7, 2026-11-01) : chaque conteneur est
  RÉSERVÉ au quota des runs du locataire (`runs.cpu.max`, `runs.memory.max`) avant la création de son pod, sous le
  verrou des lancements (`s_system.yarn_container`, `YarnContainerQuotaGuard`), avec un plafond cumulé par application
  (`yarn.containers.max`), et facturé à la fin du run (une ligne `INSTANCE` par conteneur, au type d'instance du
  catalogue qui le couvre, dimension `source=yarn-container`).

## Conséquences

- Preuves rejouables, chacune sur un cluster k3d distinct : `dev/smoke/sas-yarn.sh` (mode local : WordCount d'un
  client Hadoop stock, run `complete`) et `dev/smoke/yarn-reparti.sh` (mode réparti, pont DANS le cluster exposé
  en NodePort, client HORS du cluster : WordCount à 2 reduces et SparkPi en mode cluster SUCCEEDED, chaque
  conteneur devenu un pod du run, client sans jeton refusé, aucun SA, Role ni RoleBinding créé).
- Tests : `YarnBridgeTokensTest`, `YarnBridgeRouterTest` (401 sur chaque route, conteneurs compris),
  `BridgeManagerYarnTest`, `DistributedYarnApplicationTest`, `TemplateComplianceTest#yarnContainerPodIsRestricted`,
  `runtime-images/yarn-bridge/smoke.sh`.
- Actions hors dépôt : `YARN_BRIDGE_TOKEN_KEY` dans Infisical (dev, prod) ; digest de l'image `yarn-bridge`
  publié par la CI puis `yarnBridge.enabled: true` ; changement de la politique réseau de la plateforme hôte (ingress `graal-run` → `graal` sur
  8030 et 8031) ; pour un client externe, listener TransportServer et exposition par le VPN de l'exploitant (les clés S3 viennent
  de `graal-s3.env`, l'endpoint du bucket doit être joignable du poste).

- **Les clés de `graal-s3.env` sont durables** (amendement du 2026-10-23). Le jeton expire ; les clés, non :
  retirer `/bridge/edit`, `/identity/use` ou `/bucket/edit` ne révoque pas celles déjà téléchargées, et aucune
  rotation des clés d'un bucket n'existe aujourd'hui (celles d'un bucket géré ne se modifient pas). C'est un écart
  assumé à la règle « un secret lu sous l'authentification système ne sort pas vers un utilisateur ». Pour un
  bucket déclaré (`s3`, non géré), ce sont les clés saisies par qui l'a déclaré, peut-être plus larges que le
  bucket : à déclarer avec un utilisateur S3 borné au bucket. La cible est un identifiant STS temporaire, borné
  au bucket et de la durée du jeton.
- `fs.s3a.endpoint` vient de la métadonnée `s3_endpoint` du pont (l'endpoint vu du poste client), pas de celui
  du bucket : un éditeur du pont choisit où le client envoie son staging — il a déjà les clés.

## Ce qui ferait changer d'avis

- Des applications longues qui doivent survivre à un redémarrage du pont : un magasin d'état (en base) pour
  l'ordonnanceur émulé.
- Beaucoup de petits conteneurs : un pod par conteneur coûte un démarrage de pod chacun ; des NodeManagers
  partagés (plusieurs conteneurs par pod) deviendraient préférables.
- Un RSSI qui refuse toute surface RPC Hadoop, même interne : le pont reste alors coupé (`yarnBridge.enabled`)
  et les types `hadoop` / `mapreduce` lancés depuis graal suffisent.
