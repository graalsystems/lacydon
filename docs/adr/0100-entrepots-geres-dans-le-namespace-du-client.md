# ADR 0100 — Un entrepôt géré (PostgreSQL, MySQL, MariaDB, Trino dédié, Starburst) se déploie dans le namespace d'une infrastructure fiable du client

**Date** : 2026-10-28 · **Statut** : **acceptée** (demande de Vincent, 2026-10-28 : « normalement on peut créer et gérer
une base Postgres dans la feature de datawarehouse dans graal » ; « fais postgres et reprends également les autres
technos » ; « c'est censé être déployé dans le namespace du client ») · **Amende** : D-O12
([ADR 0021](0021-decisions-de-conception-du-27-09.md)), [ADR 0020](0020-iceberg-catalogue-jdbc.md) §3,
[ADR 0088](0088-infrastructure-par-kubeconfig-et-namespace.md) §6 (« l'entrepôt n'est pas concerné ») · **Rouvre** :
dette 53 (Starburst) de `backend/CLAUDE.md`

## Contexte

Le type `managed` d'un entrepôt ne sert plus aujourd'hui qu'un **schéma du Trino de la plateforme** (D-O12, ADR 0020 §3).
Starburst répond 501 (dette 53 : image et proxy de metastore hors Harbor). Tout autre moteur
(`PostgreSQLOptions`, `MySQLOptions`, `MariaDBOptions`…) n'est accepté qu'en `external` : une connexion JDBC vers une base
qui existe déjà. Relu dans l'import S0 du legacy (`752b234f`) : il déployait un Trino par locataire (`dwh.*.ftl`) et
Starburst (`starburst.*.ftl`, avec sa base de métadonnées PostgreSQL/MySQL/MariaDB/Oracle). Les gabarits sont encore là,
inatteignables.

D-O12 avait une raison : ne rien matérialiser de long et de secret dans `graal-run`, partagé et exécutant du code
d'utilisateur (règle 9 : aucun Secret hors du run). Une base gérée demande au contraire un mot de passe, un volume et
une vie longue. L'ADR 0088 §6 a ouvert depuis la voie qui manquait : les charges SERVIES (espace, noyau, endpoint, flux)
vivent dans le namespace d'une infrastructure FIABLE du client, avec les droits de son kubeconfig.

Besoin immédiat : le double run de client360 sur graal doit écrire dans une base séparée de la sienne, et cette base
doit être une base que graal sait créer et gérer.

## Décision

1. **Un entrepôt `managed` se déploie sur une infrastructure.** `infrastructure_id` est exigé pour tout moteur autre que
   `trino` en mode schéma de la plateforme. L'infrastructure doit être **Kubernetes, fiable** (ADR 0088 §4), avec un
   **namespace propre** : jamais `graal.run.namespace` (`graal-run`), jamais le namespace de la plateforme ni `kube-*`.
   Sinon 400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, nommé. graal n'agit qu'avec les droits du kubeconfig (ADR 0088 §2) ;
   le contrôle `POST /infrastructures/{id}/check` vérifie en plus `statefulsets`, `persistentvolumeclaims` et `secrets`.
2. **Moteurs** :
   - **PostgreSQL** (`PostgreSQLOptions`) et **MySQL / MariaDB** (`MySQLOptions`, `MariaDBOptions`) : un StatefulSet à
     une réplique, un volume persistant (`volumeClaimTemplates`, taille choisie ; classe de stockage **obligatoire**, sur Ceph RBD, jamais
     local-path ni hostPath : elle vient de l'infrastructure (champ posé par l'opérateur, p. ex. `csi-rbd-sc` sur le paved
     road) ou de `storage_class` s'il est donné ; le namespace du paved road interdit local-path par le quota. Lot 1 : l'infrastructure n'a pas encore ce champ, `storage_class` est donc requis (400
     `MISSING_PARAMETER` nommé) ; suite : champ de classe sur l'infrastructure, `storage_class` en surcharge), un Service ClusterIP, une NetworkPolicy (entrée depuis le namespace de la plateforme, depuis
     les pods du même namespace et depuis les pods de RUN du locataire dans `graal-run`, sélectionnés par namespace + label `tenant_id` ; la sortie du run vers `<service>.<ns>.svc:port` est ouverte par sa propre NetworkPolicy), image Harbor (`dockerhub-proxy`), PSA restricted. Le mot de passe du superutilisateur
     est tiré par graal-api, posé dans un Secret du namespace du CLIENT (possédé par le StatefulSet) et scellé dans le
     coffre du locataire (ADR 0015) ; il n'est jamais rendu par un GET. `host` et `port` de l'entrepôt sont posés par le
     serveur (`<service>.<namespace>.svc`) : l'entrepôt se lit ensuite comme un entrepôt externe (JDBC, ADR 0070).
   - **Trino dédié** (`TrinoOptions` avec `infrastructure_id`) : les gabarits `dwh.*` du legacy, image Harbor
     `graal-runtime/trino`, coordinateur et workers. Sans `infrastructure_id`, `trino` reste un schéma du Trino de la
     plateforme (D-O12 inchangée pour ce cas).
   - **Starburst** : les gabarits `starburst.*`, sous trois conditions vérifiées au démarrage, sinon 501
     `datawarehouse.starburst` comme aujourd'hui : images tirées par le proxy Harbor du registre Starburst, licence
     fournie par l'exploitant, plus de proxy de metastore tiré de docker.io.
3. **Cycle de vie** : création, arrêt / reprise (réplicas 0 ↔ 1), suppression. La suppression garde le volume par défaut
   (`PersistentVolumeClaimRetentionPolicy: Retain`) ; `?purge=true` le supprime. Pas de sauvegarde ni de haute
   disponibilité dans ce lot : elles restent celles du cluster du client.
4. **Quotas** : un entrepôt géré compte dans `datawarehouses.max` et, pour son pod, dans `runs.cpu.max` /
   `runs.memory.max` comme un espace en marche.

## Conséquences

- Le double run de client360 obtient sa base : un PostgreSQL géré par graal dans un namespace fiable ouvert au
  locataire client360, avec un vrai superutilisateur. Les migrations et les rôles de client360 (`bi_*`, `dbt`, `dlt`,
  `migrator`, RLS) s'y rejouent ; ses CronJobs et sa base `analytics` ne sont pas touchés.
- Il faut, par client, une infrastructure fiable à namespace propre. Sur le paved road : namespace, Role
  (`graal-scheduler` + `statefulsets`, `persistentvolumeclaims`, `secrets`), classe de stockage et réseau
  `graal` → namespace, posés par une PR d'infrastructure de l'exploitant (comme `graal-demo`).
- **Infrastructure privée à un locataire** : `POST /infrastructures?private_tenant_id=<locataire>` (addition de contrat) crée une
  infrastructure fiable PRIVÉE à ce locataire ; administrateur de la plateforme seul (403 `PRIVATE_TENANT_PLATFORM_ADMIN_ONLY`,
  avant le corps), 404 `TENANT_NOT_FOUND` si le locataire est inconnu. Ni quota ni rôle propriétaire : la plateforme l'écrit, le
  locataire l'utilise. Une infrastructure globale ou partagée reste refusée pour un entrepôt géré.
- Le contrat ne perd rien : les discriminants existent déjà (`postgresql`, `mysql`, `mariadb`, `trino`, `starburst`) ;
  les champs ajoutés (`storage_size`, `storage_class`) sont additifs.

## Lot 2 — Trino dédié et Starburst (2026-10-28, `feat/entrepots-geres-trino-starburst`)

**Ce qui est livré**

- **Trino dédié** = `trino` AVEC `infrastructure_id` (`DataWarehouseEngines.isDedicatedSqlEngine`) ; même règle de lieu
  que le lot 1 (`RelayedWorkloads.managedDatabaseRefusal` : fiable, privée au locataire, namespace propre). Sans
  `infrastructure_id`, rien ne change : schéma du Trino de la plateforme (D-O12). Adaptateur
  `KubernetesManagedSqlEngineSchedulerAdapter` (port `ManagedSqlEngineSchedulerAdapter`) ; l'ancienne branche Trino de
  `KubernetesDataWarehouseSchedulerAdapter` (`docker.io/trinodb`, Ingress) répond 501 `datawarehouse.trino`.
- **Objets**, tous dans le namespace du client, tous possédés par le Deployment du coordinateur : coordinateur et
  workers (`number_workers` de 0 à `graal.datawarehouse.managed.trino.max-workers`, 4 ; 0 = le coordinateur exécute),
  ConfigMap, Service ClusterIP, NetworkPolicy, Secret. Le coordinateur est créé à **zéro réplique**, puis tout le reste,
  puis la mise à l'échelle : aucun pod du moteur ne tourne sans sa policy. Plus d'Ingress (`dwh.ingress.yaml.ftl`
  supprimé), ni jeton de ServiceAccount, ni volume. Verbes : ceux du Role `graal-scheduler`, rien de plus.
- **Gabarits `dwh.*` réécrits** sur la configuration durcie du Trino de la plateforme : PSA restricted, uid 1000,
  rootfs en lecture seule, trois sondes, aucune capacité.
- **Accès** : HTTPS 8443 seul pour les clients — Trino ne vérifie un mot de passe qu'en HTTPS et croit `X-Trino-User`
  en HTTP. **Certificat auto-signé généré par graal-api** (RSA 2048, noms du Service en SAN, 825 jours), clé dans le
  Secret du client, certificat PUBLIC rendu en `tls_certificate` et **épinglé** par graal-api (chaîne et nom :
  `PinnedCertificates`, `JdbcDataWarehouseSqlAdapter.dedicatedConnection`). **Un seul compte, `graal_ro`, non
  administrateur** : mot de passe tiré par graal-api, haché en bcrypt dans le Secret du client, scellé dans le coffre
  du locataire (ADR 0015) ; règles d'accès fichier : lecture seule sur `tpch` et, dans `system`, sur les seuls schémas
  `jdbc` et `metadata` (le listage d'un pilote JDBC) ; refus explicites de `system.runtime` (le texte de toutes les
  requêtes, les nœuds ; mesuré : « Access Denied ») — `information_schema`, que Trino ouvre toujours, n'en montre que
  ce que les règles laissent voir —, de toute procédure, de l'information système, de la vue des
  requêtes d'autrui (revue de sécurité de #439) ; aucune usurpation (`impersonation` refusée). HTTP 8080 sert les seuls
  échanges internes, signés par un secret partagé. Le certificat épinglé est écrit dans un sous-répertoire 0700 du
  répertoire temporaire de graal-api, et un fichier déjà présent n'est réutilisé que si son CONTENU est le PEM attendu.
- **Revue de sécurité de #439** (2026-10-28) : `host`, `port`, `tls_certificate` effacés à la création de TOUT `trino`
  ou `starburst` (externe compris) ; le `type` d'un entrepôt ne change plus par PATCH (400) ; un moteur dédié exige
  aussi `infrastructure_id` ; start/stop/suppression/état rejouent la règle de lieu avant tout appel au cluster (lot 1
  compris) : une infrastructure devenue non fiable, partagée ou pointée sur `graal-run` est refusée par son nom pour
  start/stop, et la suppression de la ligne comme l'état ne touchent plus au cluster (WARN).
- **Catalogue `tpch` seul** (données générées) : le moteur ne sort pas de son namespace. **Iceberg de la plateforme
  NON ouvert** ; il faudrait, explicitement : le catalogue REST (Polaris, 8181, namespace de la plateforme) et le
  point S3 (RGW) en `ipBlock` /32 sur son port, plus des identifiants S3 en lecture — à décider dans un lot suivant.
- **NetworkPolicy** : 8443 depuis graal-api (namespace + labels de la plateforme, rendus seulement s'ils sont posés),
  depuis les runs du locataire dans `graal-run` (namespace + `tenant_id`) et depuis les pods du locataire porteurs
  du label `graal.systems/datawarehouse-client: <service>` ; 8080 entre les pods du moteur seulement ; sortie : DNS
  et les pods du moteur.
- **Image** : `registry.example.com/graal-runtime/trino` épinglée par digest (celle du chart : Trino 483, netty
  corrigé, signée), projet PUBLIC — aucun secret de tirage chez le client. **Écart** à la demande, qui citait
  `graal/trino` : ce projet est privé (HTTP 401 en anonyme, mesuré le 2026-10-28) et exigerait un secret de tirage de
  la plateforme dans le namespace du client.
- **Cycle de vie** : `POST …/start|stop` (réplicas du coordinateur 0 ↔ 1, workers 0 ↔ N), `DELETE` (le cluster puis
  le secret scellé). Statut lu sur le coordinateur. PATCH : `host`, `port`, `tls_certificate`, l'infrastructure, les
  types d'instance et le nombre de workers d'un moteur dédié ne changent pas en place (400).
- **Starburst** : 501 `datawarehouse.starburst` par défaut. Ouvert seulement si, **au démarrage**, (a) l'image vient
  de Harbor (`GRAAL_DATAWAREHOUSE_STARBURST_IMAGE`), (b) la licence de l'exploitant est un fichier lisible
  (`GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE`, monté depuis un Secret de la plateforme, jamais dans git), (c) le
  Deployment rendu ne cite aucune image hors Harbor ni aucun `meta-proxy`. La raison du refus est journalisée une fois.
  Mêmes gabarits que Trino (fichiers sous `/etc/starburst`, licence montée depuis le Secret du client).
  **Risque accepté (revue de sécurité de #439)** : la licence de l'EXPLOITANT est recopiée dans le Secret du moteur, dans
  CHAQUE namespace client qui en reçoit un ; quiconque lit les Secrets de ce namespace la lit (c'est l'infrastructure
  fiable du locataire : ses administrateurs, et le kubeconfig que graal y tient). Pas d'alternative bon marché : un pod
  ne monte que les Secrets de son propre namespace, et SEP lit sa licence dans un fichier local au démarrage. Ce qui la
  réduirait : une licence PAR client (fournie par Starburst), ou un serveur de licences — hors de ce lot. L'exploitant
  qui active Starburst accepte ce partage ; à écrire dans son contrat avec Starburst.
- **Usage** : un moteur dédié est facturé comme un Starburst géré (`UsagePeriods`). **Quotas** : `datawarehouses.max`
  seulement — ses pods ne comptent PAS dans `runs.cpu.max` / `runs.memory.max` (décision §4 non appliquée, ni au lot 1
  ni ici).
- **Contrat** (additif) : `ManagedOptions.host|port|tls_certificate` (lecture seule), `TrinoOptions.worker_instance_type|
  coordinator_instance_type`, descriptions de start/stop ; `createDataWarehouse` déclare le corps `Error` de son 400
  et son 501 (la console retire ses quatre écarts `MANAGED_WAREHOUSE_CONTRACT_DEFECTS`).

**Preuves** : `DedicatedSqlEngineTemplateComplianceTest`, `DedicatedSqlEngineSchedulerObjectsTest` (apiserver simulé :
ordre de création, propriétaires, aucun Secret dans `graal-run`, aucun Ingress), `DedicatedSqlEngineManagerTest`
(création, nettoyages, refus, 501), `TemplateComplianceTest#dedicatedSqlEngineIsCompliant`, et sur k3d
`DedicatedTrinoK3dLiveTest` lancé par `dev/smoke/trino-dedie-k3d.sh`. **Mesuré le 2026-10-28 sur k3d `graal`**, namespace
jetable PSA `restricted` (enforce), le VRAI adaptateur sous le jeton d'un ServiceAccount lié au seul Role
`graal-scheduler` (recopié de `graal-run`) : coordinateur + 1 worker `running`, puis par le chemin JDBC de graal-api
(HTTPS, certificat épinglé, port-forward) `SELECT 1` = 1, `current_user` = `graal_ro`, `tpch.tiny.nation` = 25 lignes,
`system.runtime.nodes` = 2 ; `CREATE SCHEMA` et `SET SESSION AUTHORIZATION` refusés par le moteur ; mauvais mot de passe
→ « Authentication failed ». NetworkPolicy depuis des pods PSA restricted : membre → 8443 **200** ; pod sans label →
8443 **000** (curl 7, rejet de kube-router) ; membre → 8080 avec `X-Trino-User` **000** (curl 7). Démontage : plus
aucun objet du moteur, namespace supprimé. Test vert en 119,9 s. **Rejoué après la revue de sécurité** (mêmes conditions,
vert en 121,9 s) : le listage JDBC (`getTables`, `system.jdbc`) passe ; `system.runtime.queries`, `.nodes`, `.tasks` →
« Access Denied: Cannot select from table … » ; `system.information_schema` reste lisible — Trino ouvre toujours
`information_schema`, FILTRÉ par les règles — et n'y montre aucune table de `runtime` (0) ; tout le reste comme avant
(le compte des nœuds, désormais refusé à `graal_ro`, n'est plus mesuré : les workers se lisent sur leur Deployment). Deux défauts trouvés par ce passage et corrigés : un
CN de 71 caractères refusé par BouncyCastle (RFC 5280 : 64 ; le CN est désormais le nom du Service,
`SelfSignedCertificateTest`) ; un pod membre neuf n'est admis par kube-router qu'après quelques secondes (sondes
réessayées ~40 s). **Image** : le nœud k3d de ce poste ne résout pas `registry.example.com` (« lookup …: Try
again », pour `graal/trino:483` comme pour `graal-runtime/trino`) et le démon Docker Desktop ne le joint pas ; l'image
du chart a été tirée depuis WSL par `crane` (digest `sha256:a9e76033…` vérifié) et importée par tag
(`GRAAL_TEST_K3D_IMPORT=1`).

**Ce qui n'est pas vérifié** : Starburst contre une vraie image et une vraie licence (chemins `/etc/starburst` de SEP
lus dans sa documentation, pas éprouvés) — la dette 53 reste ouverte ; la rotation du certificat (825 jours, aucune) ;
un client JDBC hors graal-api qui épingle le certificat ; un Trino dédié sur le paved road (Role du namespace client
à poser par une PR d'infrastructure de l'exploitant, comme au lot 1).

## Suites — TLS des bases gérées, quotas, Starburst prêt à activer (2026-10-30, `feat/entrepots-geres-suites`)

**TLS des bases gérées (PostgreSQL, MySQL, MariaDB).** À la création, graal-api génère un certificat auto-signé par
entrepôt (`SelfSignedCertificate`, celui du Trino dédié du lot 2) dont les SAN sont les noms du Service
(`dw-<sig>.<ns>.svc` d'abord — l'hôte que graal-api utilise —, puis `dw-<sig>`, `dw-<sig>.<ns>`,
`dw-<sig>.<ns>.svc.cluster.local`). La clé privée part dans un Secret `kubernetes.io/tls` du namespace du CLIENT,
`<dw>-tls` (possédé par le StatefulSet, un Secret à lui : le Role n'accorde pas `patch secrets`), monté en 0600 sous
`/etc/graal-tls` (le kubelet y ajoute la lecture du groupe `fsGroup` 999 : `root:999 0640`, ce que PostgreSQL accepte
pour une clé appartenant à root). PostgreSQL : `-c ssl=on -c ssl_cert_file=… -c ssl_key_file=…` ; MySQL / MariaDB :
`mysqld|mariadbd --ssl-cert --ssl-key`. **TLS offert, pas imposé** : ni `hostssl` seul ni `require_secure_transport`,
parce que des clients du locataire (PyMySQL de dlt, `sslmode=disable`) ne le négocient pas par défaut ; `require`
reste valable. Le certificat (public) est rendu en `GET` (`ExternalOptions.tls_certificate`, lecture seule,
`NON_EMPTY` : addition de contrat), refusé en écriture (400), effacé sur un entrepôt externe. graal-api se connecte en
**verify-full contre ce seul certificat** (`ExternalJdbc.pinned` : `sslrootcert` pour pgjdbc ; `serverSslCert` pour
MariaDB Connector/J, `allowPublicKeyRetrieval=false`), quel que soit `ssl_mode`.

**Migration du lot 1** (`client360-analytics-graal` sur dev, créé sans TLS) : au prochain `POST /datawarehouses/{id}/start`,
graal-api voit l'absence de certificat dans la ligne, crée le Secret `-tls` et re-rend le gabarit du pod
(`enableTls`, get + patch du StatefulSet) : le pod redémarre une fois (courte coupure), le volume et ses données ne
bougent pas, puis la ligne reçoit le certificat. Rien n'est fait au démarrage de graal-api ni sans `start` : c'est un
geste de l'exploitant, au moment qu'il choisit.

**Quotas.** Les pods d'une base gérée ou d'un moteur dédié EN MARCHE comptent dans `runs.cpu.max` /
`runs.memory.max`, comme un espace de travail (`RunFootprint.ofDataWarehouse` : le type d'instance du pod ; pour un moteur
dédié, le coordinateur plus N workers de leur type). Contrôle à la création et au `start`, sous le même verrou que les lancements de runs
(`DataWarehouseQuotaGuard`, 400 `QUOTA_EXCEEDED`, erreurs existantes) ; libération au `stop` (colonne
`s_system.datawarehouse.stopped`, changelog additif `job-updates-2026-10-30-datawarehouse-stopped`) et à la suppression.
Sur dev, `client360-analytics-graal` compte désormais dans les quotas de son locataire.

**Starburst prêt à activer.** L'image passe par le projet Harbor PRIVÉ `starburst-proxy` (proxy du registre
Starburst) : elle se tire avec l'identifiant de la PLATEFORME, comme les images GPU privées
(`RegistryPullSecret#platformAuth`) — robot `robot$graal-starburst-puller` (lecture seule sur ce seul projet), coffre
graal `/app` `STARBURST_PULL_USERNAME` / `STARBURST_PULL_PASSWORD` → `GRAAL_DATAWAREHOUSE_STARBURST_PULL_*` (facultatives).
graal-api crée `dw-<sig40(datawarehouse_id)>-pull` (nom EXACT : la règle Kyverno de l'infra n'admet que lui pour un pod
moteur du namespace client), possédé par le Deployment coordinateur, cité en `imagePullSecrets` seulement pour une image
sous `registry.example.com/starburst-proxy/` ; image sous ce préfixe sans identifiant : 501. Licence : clé
`STARBURST_LICENCE`, montée en fichier par le chart (`api.starburst.enabled`, volume `optional`) →
`GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE`. Allumé dans `values-dev.yaml` avec
`starburst-proxy/starburstdata/starburst-enterprise:482-e.6`. Lu dans l'image 482-e.6 (Docker Hub
`starburstdata/starburst-enterprise`) : uid 1000, ni curl ni grep (sondes `httpGet /v1/info`), la licence est lue au
chemin RELATIF `etc/starburstdata.license` — montée sous le répertoire de données, le répertoire d'installation et
`/etc/starburst`. **La licence du coffre de dev a expiré le 2024-10-22** : graal ne lit pas sa date et ne la refuse
pas ; SEP refuse alors ses fonctions sous licence (« Valid license required to use the feature »).

**Mesuré** : `ManagedDatabaseTlsK3dLiveTest` lancé par `dev/smoke/entrepots-tls-k3d.sh`, le 2026-10-30 sur k3d `graal-rt` (k3s 1.31.14), namespace jetable PSA `restricted` (enforce), le VRAI adaptateur sous le jeton d'un ServiceAccount lié au seul Role de `deploy/install/graal-run-rbac.yaml` + `statefulsets` et `persistentvolumeclaims` ; images `dockerhub-proxy/library/{postgres:17,mysql:8.4,mariadb:11.4}` tirées par `crane` et importées par tag. Vert, 3 tests, 306 s script compris. Pour chacun des trois moteurs : pod prêt avec le volume `tls` en 0600 et `fsGroup` 999 ; chemin JDBC de graal-api (`ExternalJdbc.connect`, politique de destination gérée, certificat de la ligne, port-forward, nom du Service résolu par le fichier hosts de la JVM) en verify-full : PostgreSQL `pg_stat_ssl.ssl` = `t`, TLSv1.3, `current_user` = `graal_ro` ; MySQL et MariaDB `Ssl_cipher` = `TLS_AES_256_GCM_SHA384`, `graal_ro@%` ; un AUTRE certificat aux mêmes noms est refusé ; depuis un pod client du namespace (image du moteur, PSA restricted, labels de membre) : PostgreSQL `psql sslmode=verify-full` sur `.svc` et `.svc.cluster.local` → `t`, `sslmode=require` → `t`, `sslmode=disable` → `f` (accepté : TLS offert, pas imposé) ; MySQL `--ssl-mode=VERIFY_IDENTITY` (les deux noms) et `REQUIRED` → `TLS_AES_128_GCM_SHA256` ; MariaDB `--ssl-verify-server-cert` (les deux noms) et sans vérification → `TLS_AES_256_GCM_SHA384`. Migration du lot 1 (PostgreSQL) : StatefulSet remis dans l'état du lot 1 (sans args ni volume `tls`, Secret `-tls` supprimé) → connexion sans épinglage `ssl` = `f` ; `enableTls` → rollout, MÊME volume (`pvc-9ea354d4…`), verify-full `t`. Démontage : plus aucun objet, namespace supprimé. Un défaut du test trouvé par le premier passage (un CN de plus de 64 caractères pour le certificat témoin) ; aucun du code.

**Revue de sécurité de #466 (2026-10-30, aucun bloquant, 7 mineurs).** Corrigés : (1) deux `start` concurrents d'une
base du lot 1 pouvaient laisser la ligne avec le certificat A et le Secret avec la clé B, pour toujours — le Secret
`<dw>-tls` n'est plus jamais remplacé tant qu'il est le nôtre (possédé par le StatefulSet) : la première création gagne,
l'autre reçoit 409 et relit son certificat, une tentative interrompue est reprise ; seuls un Secret étranger ou incomplet
sont remplacés (`enableTls`, `ManagedDatabaseSchedulerObjectsTest#concurrentStartsAgreeOnOneCertificate`) ; (2) un échec
APRÈS le déploiement (ligne, quota, index) annulait la ligne mais laissait StatefulSet, volume et Secrets dans le
namespace client — ils sont purgés, puis la ligne et le secret scellé (`ManagedDatabaseManagerTest#aFailureAfterTheDeploymentRemovesTheClusterObjects`) ;
(5) le compte de pull Starburst doit être dans `graal.datawarehouse.starburst.pull.allowed-usernames`
(`robot$graal-starburst-puller` par défaut) et ne jamais être celui des images de runtime privées, sinon 501 dit une
fois au démarrage ; (6) `RegistryPullSecret.Auth` ne rend plus son mot de passe dans `toString` ; (7) `POST …/start`
n'a plus de transaction englobante : les appels au cluster (Secret, rollout, mise à l'échelle) se font hors transaction,
la ligne du certificat et le passage des quotas chacun dans une transaction courte
(`ManagedDatabaseManagerTest#startCallsTheClusterOutsideAnyTransaction`). Assumés et documentés ici : (3) **le TLS est
offert, pas imposé** — PostgreSQL accepte encore `sslmode=disable` (mesuré : `ssl = f`), MySQL/MariaDB une connexion
sans TLS ; graal-api, lui, est toujours en verify-full ; l'imposer (`hostssl` seul, `require_secure_transport=ON`)
attend que les clients des locataires (PyMySQL de dlt notamment) soient passés en TLS ; (4) **une base créée avant le
TLS reste en clair jusqu'à son prochain `start`** — elle se reconnaît en `GET` à l'ABSENCE de `tls_certificate` (pas de
champ `tls` ajouté : l'absence suffit et le contrat n'a pas à grossir pour un état transitoire).

**Mesuré sur dev le 2026-10-30** (graal-api `a062dbdb`, namespace `graal-client360`) :
- **TLS d'une base du lot 1** : `POST …/start` sur `client360-analytics-graal` → 202, Secret `<dw>-tls` créé, pod relancé
  (volume Ceph intact, ~30 s), `show ssl` = `on`, connexion `sslmode=require` en TLSv1.3 ; `tls_certificate` rendu dans
  `options` ; graal-api relit ses 291 tables par la connexion épinglée.
- **Starburst réel** (`starburst-enterprise:482-e.6` tiré du proxy Harbor par `dw-<sig40>-pull`, licence EXPIRÉE) :
  SEP démarre (`SERVER STARTED`, aucun refus lié à la licence), répertoire courant du launcher = `/data/engine`. Par
  graal-api : `select count(*) from tpch.tiny.nation` → 25, `current_user` → `graal_ro`, `system.runtime.queries` et
  `.nodes` → « Access Denied ». **Défaut trouvé** : le launcher lie lui-même `<data dir>/etc` au répertoire de
  configuration et refuse de démarrer si le chemin existe (« path /data/engine/etc exists and is not a symlink ») ; la
  licence était montée là. Corrigé (montage retiré, la licence reste dans `/etc/starburst` et l'installation) ; preuve
  faite sur dev en retirant ce montage à la main sur l'entrepôt d'essai `client360-starburst-essai`.
- **Quotas** : client360 n'a aucune ligne `runs.*` propre (défauts de la plateforme) : rien n'a été refusé.

**Démarrage du coordinateur (2026-10-30, `fix/streams-page-infra-secrets-trino-starting`).** La sonde de disponibilité
de SEP (`httpGet /v1/info`) passe avant `SERVER STARTED` : `/v1/info` répond 200 dès que le serveur HTTP écoute, avec
`"starting":true` dans le corps, qu'une sonde `httpGet` ne lit pas (et l'image n'a ni curl ni grep pour une sonde
`exec`). La sonde Kubernetes ne change donc pas ; graal-api lit le corps lui-même (`TrinoStartup`) : `GET /v1/info`
(ressource publique de Trino : aucun identifiant ne part) par un client HTTPS du JDK épinglé sur le certificat de
l'entrepôt (vérification complète, nom d'hôte compris), vers le même hôte que le JDBC (politique de destination des
entrepôts gérés), délai 3 s. (1) **État** : un coordinateur prêt pour Kubernetes dont `/v1/info` dit `starting:true`
est rendu `starting` (`DataWarehouseManager`, la console relit déjà la fiche toutes les 3 s dans cet état) ; une
sonde muette ou en erreur garde l'état du cluster. (2) **Requête** : un échec sur un moteur dédié dont l'erreur dit le
démarrage (`SERVER_STARTING_UP` 65548, `NO_NODES_AVAILABLE` 65541, ou leur message) ou dont `/v1/info` dit
`starting:true` sort en **503 `DATAWAREHOUSE_STARTING` avec `Retry-After: 10`** au lieu du 400
`DATAWAREHOUSE_QUERY_FAILED` ; la sonde ne part qu'après un échec. Preuves : `TrinoStartupTest` (faux coordinateur
HTTPS : `starting` vrai puis faux, autre certificat et nom hors certificat refusés, 503 nommé), `RefusalStatusTest`,
`DedicatedSqlEngineManagerTest#readyButStartingStaysStarting`.

**Ce qui n'est pas vérifié** : ce correctif contre le vrai SEP sur dev (non redéployé) — en particulier le code
d'erreur que rend SEP 482-e.6 pendant ces ~30 s (les codes 65541/65548 sont ceux de la SPI de Trino, relus de
mémoire, pas dans le dépôt : la sonde `/v1/info` couvre le cas où ils diffèrent) ; la rotation du certificat (aucune,
825 jours) ; un Starburst avec workers (`number_workers` > 0).

## Addendum du 2026-11-12 — le compte de MIGRATION d'une base gérée (`fix/migration-base-geree`)

**Constat (dev, 2026-11-12, #826)** : un job `database-migration` visant une base PostgreSQL gérée recevait au Secret de
son run le compte de l'entrepôt, `graal_ro` (`default_transaction_read_only = on`, `pg_read_all_data`) : `cannot execute
CREATE TABLE in a read-only transaction` (runs `479e7838`, `bb1133c7`). Le superutilisateur ne sort jamais du namespace du
client (règle gardée). « Migrer une base gérée » ne marchait donc pas du tout.

**Décision.**

1. **Un compte de migration par base gérée**, `graal_migrate` (`ManagedDatabaseSchedulerAdapter.MIGRATION_USER`), pour
   les trois moteurs relationnels :
   - **PostgreSQL** : `LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS`, réglages de rôle remis à zéro
     (`RESET ALL` : jamais `default_transaction_read_only`) ; `CONNECT, TEMPORARY, CREATE` sur SA base (il peut y créer des
     schémas) ; `USAGE, CREATE` sur `public` (PostgreSQL 15+ ne le donne plus à PUBLIC). Il possède ce qu'il crée. Ni
     `pg_read_all_data` ni `pg_write_all_data` (ils valent pour TOUTES les bases du serveur), aucun droit sur les objets
     d'un autre.
   - **MySQL / MariaDB** : `ALL PRIVILEGES ON \`<base>\`.*` — privilèges de base seulement : ni `FILE`, `SUPER`,
     `PROCESS`, `CREATE USER`, ni `GRANT OPTION`, rien sur une autre base. `DROP` y est compris (Liquibase supprime des
     tables), donc `DROP DATABASE <sa base>` aussi : assumé, c'est l'équivalent de tout supprimer, ce que l'écriture permet.
     **`_` est un joker dans un GRANT de niveau base** (revue de sécurité du 2026-11-12, bloquant) : une base `my_ql`
     aurait donné ALL sur `mysql.*`, les tables de droits, donc le superutilisateur. Le script échappe `_`
     (`${DB//_/\\_}`), l'init de `graal_ro` aussi (bases créées désormais ; une base existante dont le nom porte `_`
     garde le `SELECT` de `graal_ro` à joker, à corriger à la main par son administrateur), et `prepare` refuse les noms
     réservés (`mysql`, `sys`, `performance_schema`, `information_schema`, `template0`, `template1`, sans casse).
   - **Réalignement** : à chaque démarrage, PostgreSQL retire aussi les APPARTENANCES de rôle posées à la main
     (`REVOKE … GRANTED BY … CASCADE` de ce que liste `pg_auth_members`), MySQL / MariaDB tous ses privilèges
     (`REVOKE ALL PRIVILEGES, GRANT OPTION`) avant de redonner les siens (PostgreSQL : `log_min_duration_statement = -1`
     aussi dans la session). Ne sont PAS repris : les droits sur des OBJETS
     que l'administrateur de PostgreSQL lui aurait donnés à la main (une table d'un autre schéma), ni, sur MySQL /
     MariaDB, un RÔLE ou un `PROXY` accordé à la main (seul un superutilisateur le peut : ce sont ses gestes). Sur MySQL
     / MariaDB, le même conteneur réaligne aussi `graal_ro` (`SELECT` sur SA base seulement, échappé) : une base créée
     avant l'échappement est corrigée à son premier démarrage avec le conteneur ; un échec sur `graal_ro` est journalisé
     et ne bloque pas le compte de migration.
   - **Session du script PostgreSQL** : `search_path = pg_catalog, pg_temp`, mot de passe lu par `\getenv` (jamais sur la
     ligne de commande de `psql`, visible dans `/proc`), `log_statement = none` et `log_min_error_statement = panic` (une
     instruction en échec ne recopie pas l'`ALTER ROLE … PASSWORD` dans le journal du pod).
2. **Posé DANS le namespace du client** : un second conteneur du pod, `accounts` (même image Harbor que le moteur, PSA
   restricted, rootfs en lecture seule, 50m / 64 Mi, aucune sonde), attend le serveur sur la boucle du pod, crée le compte
   s'il manque et RÉALIGNE ses attributs, son mot de passe et ses droits à CHAQUE démarrage du pod (un privilège posé à la
   main est repris), puis attend. Il lit le superutilisateur dans le Secret `<dw>-auth`, comme le moteur : le
   superutilisateur ne quitte pas le namespace, graal-api ne le connaît toujours pas. Pas de sonde : un compte qui ne se
   pose pas (journal du conteneur) ne rend ni la base `failed` ni son pod non prêt. Pourquoi pas un script d'init
   (`docker-entrypoint-initdb.d`) : il ne joue qu'à la PREMIÈRE initialisation du volume, et les bases existantes
   n'auraient jamais le compte ; pourquoi pas un `pods/exec` ou une connexion de graal-api en superutilisateur : le Role
   n'accorde pas `exec`, et le superutilisateur sortirait du namespace.
3. **Mot de passe** : 40 caractères alphanumériques tirés par graal-api, dans un Secret à lui `<dw>-migrate` (possédé par
   le StatefulSet ; le Role n'accorde pas `patch secrets`) et scellé dans le coffre du locataire comme **secret TENU**
   (`HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL` = `datawarehouse_migration`) : ni `/secret/read` ni `/secret/delete` ne
   l'ouvrent ni ne le retirent — sinon le droit de lire les secrets du locataire suffirait à écrire dans la base. Son
   identifiant est dans une colonne (`s_system.datawarehouse.migration_secret_id`, changelog additif), jamais lue d'un
   corps ni rendue. Il part avec l'entrepôt (purge ou non : sans ligne, personne ne l'ouvrirait plus ; un volume réadopté
   reçoit un nouveau compte).
4. **Qui le reçoit** : le Secret du run d'un job `database-migration` dont la base cible est GÉRÉE, et lui seul
   (`KubernetesJobSchedulerAdapter#targetDatabaseAccount`), SEULEMENT si l'**IDENTITÉ** du job a **`/datawarehouse/edit`**
   sur l'entrepôt (`DataWarehouseManager#internalMigrationPassword`, sinon 400 `DATAWAREHOUSE_INVALID` nommé, AVANT
   d'ouvrir le coffre) — jamais d'après le droit du lanceur, jamais rendu par l'API. Pourquoi `edit` : c'est le droit
   d'écrire l'entrepôt, celui que `POST /datawarehouses/{id}/changes` (le journal que le `run.sh` publie à la fin du run)
   exige déjà de la même identité ; `/datawarehouse/read` ouvrirait l'écriture à un lecteur, un droit neuf ferait grossir
   le contrat sans rien borner de plus. Le lanceur garde le contrôle d'avant : il doit pouvoir lire l'entrepôt. Le secret
   compagnon de `graal_ro` n'est plus ouvert pour une base gérée. Base EXTERNE : inchangée.
5. **Rattrapage des bases existantes, au `start`** (comme le TLS) : `POST /datawarehouses/{id}/start` d'une base sans
   compte (colonne vide) crée `<dw>-migrate` (un Secret qui est déjà le nôtre est REPRIS, deux reprises concurrentes
   s'accordent sur son mot de passe ; un Secret étranger ou d'une autre forme est remplacé), re-rend le gabarit du pod
   avec le conteneur `accounts` (le pod redémarre une fois, le volume ne bouge pas), puis scelle le mot de passe et écrit
   la colonne SEULEMENT si elle est vide (une transaction courte ; le perdant retire son secret tenu). Ordre : TLS d'abord,
   compte ensuite, quotas, mise à l'échelle. Un re-rendu ne cite que les Secrets qui existent et sont les nôtres (TLS,
   migration) : un pod ne pointe jamais vers un Secret absent. Avant ce `start`, un run de migration reçoit 400 nommé
   (« POST …/start provisions it »). Rien n'est fait au démarrage de graal-api : c'est un geste de l'exploitant.
6. **Contrat** : rien d'ajouté ni de retiré (`username` d'un entrepôt géré reste `graal_ro`, le compte de lecture de
   graal-api). Règle 9 de `backend/CLAUDE.md` précisée en conséquence.

**Risques acceptés (revue de sécurité du 2026-11-12)** :

- **Le mot de passe est DURABLE.** Le run le reçoit en clair et son changelog est du code de l'utilisateur (Liquibase
  permet `sql`, `executeCommand`) : il peut le copier une fois pour toutes. Il ne tourne qu'en recréant `<dw>-migrate`
  (puis redémarrage du pod) ; retirer `/datawarehouse/edit` à l'identité ne coupe pas un mot de passe déjà copié. Ce
  n'est pas pire que le mot de passe d'une base externe remis au même run ; une rotation à la demande est « à faire ».
- **`CREATE` sur `public`** rouvre ce que PostgreSQL 15 avait fermé (famille CVE-2018-1058) : `graal_migrate` peut y
  poser une fonction ou un opérateur qu'une session SUPERUTILISATEUR à `search_path` par défaut résoudrait (le DBA du
  client, `pg_dump`/restauration). Le script `accounts`, lui, fixe son `search_path`. Consigne au client : sessions
  d'administration en `search_path = pg_catalog`. À terme : un schéma applicatif possédé par `graal_migrate`.
- **`CREATE` sur la base** permet aussi `CREATE EXTENSION` des extensions « trusted » de l'image (PostgreSQL ≥ 13), dont
  les scripts ont eu des failles d'élévation (CVE-2022-2625, CVE-2023-39417) : l'image Harbor doit suivre les versions
  mineures. Gardé parce que des migrations créent leurs schémas.
- **À chaque `start`**, graal-api OUVRE le secret tenu pour vérifier qu'il existe (une colonne dont le secret a disparu
  est vidée et le compte reposé) : un coffre injoignable fait échouer le `start`. Une vérification sans déchiffrer
  (`internalHeldSecretExists`) est « à faire ».
- **Hors de ce diff, trouvé en le prouvant sur k3d (2026-11-12)** : le `pg_hba.conf` de l'image officielle PostgreSQL
  fait CONFIANCE à `127.0.0.1` et `::1` — un `kubectl port-forward` vers le pod (droit `pods/portforward` dans le
  namespace du client, que graal-api n'a pas) ouvre tout compte sans mot de passe, `postgres` compris. **Fermé dans le
  code le même jour** (`fix/pg-hba-boucle-locale`, addendum suivant) ; **ouvert sur dev et prod** pour chaque base
  PostgreSQL gérée existante jusqu'au déploiement PUIS à son `POST /datawarehouses/{id}/start`.

**Preuves** (2026-11-12, poste) : `ManagedDatabaseMigrationAccountContainersTest` — le MÊME script que le conteneur
`accounts`, exécuté dans les images Harbor `postgres:17`, `mysql:8.4`, `mariadb:11.4` (Testcontainers) : `graal_migrate`
crée une table, l'altère, y écrit et la relit (et, PostgreSQL, un schéma) ; `CREATE ROLE` / `CREATE USER` et
`CREATE DATABASE` refusés ; rien de lisible dans une autre base ni (PostgreSQL) dans une table du superutilisateur de sa
propre base, ni `pg_read_file` ; rejoué, le mot de passe est réaligné (l'ancien refusé) et un `SUPERUSER CREATEROLE` +
`default_transaction_read_only = on` + `GRANT pg_write_all_data, pg_read_server_files` posés à la main sont repris ;
MySQL et MariaDB sur une base nommée `my_ql` : un TÉMOIN à qui l'on donne le GRANT non échappé lit bien `mysql.user`,
`graal_migrate` ni ne le lit ni ne l'écrit, ni ne crée `myXql`, et un `GRANT SELECT ON autre.*` posé à la main est repris. `ManagedDatabaseSchedulerObjectsTest` (apiserver simulé :
Secret possédé, conteneur ajouté à une base d'avant, TLS gardé, reprise concurrente, Secret étranger remplacé, suppression),
`ManagedDatabaseManagerTest` (secret tenu, colonne, transactions, perdant de la course, suppression, refus par identité),
`DatabaseMigrationAccountTest` (le run d'une base gérée reçoit `graal_migrate`, jamais le secret de `graal_ro`),
`ManagedDatabaseTemplateComplianceTest` (deux conteneurs restricted, mots de passe par `secretKeyRef`, aucune sonde).
`ManagedDatabaseTlsK3dLiveTest` étendu, **vert sur k3d `graal-rt` le 2026-11-12** (`dev/smoke/entrepots-tls-k3d.sh`,
namespace jetable PSA restricted, vrai adaptateur sous le Role `graal-scheduler` + statefulsets/PVC, images Harbor
importées par `crane`) : pour les trois moteurs, pod prêt avec ses deux conteneurs, `graal_migrate` crée une table, y
écrit, la relit, `CREATE ROLE`/`CREATE USER` refusé ; TLS et migration du lot 1 inchangés ; base d'avant le compte
(conteneur et Secret retirés) puis `enableMigrationAccount` : rollout, MÊME volume, nouveau mot de passe accepté, ancien
refusé (PostgreSQL depuis un pod du namespace : « password authentication failed » ; MySQL/MariaDB par port-forward :
1045). **Piège trouvé** : par `kubectl port-forward`, PostgreSQL acceptait l'ancien mot de passe — la connexion arrive
sur 127.0.0.1 dans le pod, que l'image officielle met en `trust` (voir « Risques acceptés »).

**Ce qui n'est pas vérifié** : le run `database-migration` de bout en bout sur dev (attend le déploiement ; à rejouer :
`GRAAL_SEED_CLIENT_SECRET=… uv run --project dev/seed python dev/smoke/balayage_cve_dev.py --tenant exemple --types
database-migration`) ; le rattrapage de `client360-analytics-graal` (son prochain `start`) ; un MySQL cible avec l'image
`liquibase` (le pilote MySQL propriétaire n'y est pas, §3.15) ; un message d'erreur de PostgreSQL qui recopierait
l'`ALTER ROLE … PASSWORD` dans le journal du pod (seulement si l'instruction échoue ; même risque que l'init de `graal_ro`).

**Ce qui ferait changer d'avis** : un opérateur de bases (Zalando, MariaDB Operator) qui gère ses comptes (le conteneur
`accounts` disparaîtrait) ; un besoin de migrer des objets créés par le superutilisateur (il faudrait `REASSIGN OWNED`
ou un rôle propriétaire du schéma applicatif, geste de l'administrateur du client) ; un besoin de séparer « migrer » et
« éditer l'entrepôt » (un droit `/datawarehouse/migrate`, addition de contrat) ; une rotation du mot de passe à la demande
(aujourd'hui : il ne tourne qu'en recréant le Secret).

## Addendum du 2026-11-12 (suite) — la boucle locale du pod d'une base gérée (`fix/pg-hba-boucle-locale`)

**Constat (k3d, 2026-11-12, pendant #833)** : l'image officielle `postgres:17` initialise son volume avec
`local all all trust`, `host all all 127.0.0.1/32 trust` et `host all all ::1/128 trust` (l'entrypoint n'ajoute que
`host all all all scram-sha-256`). Un `kubectl port-forward` arrive sur 127.0.0.1 DANS le pod : quiconque a
`pods/portforward` dans le namespace du client (pas graal-api) ouvrait tout compte sans mot de passe, `postgres`
compris. Reproduit à chaque passage par les deux preuves ci-dessous (volume d'avant : `postgres` sans mot de passe →
accepté), qui ne sont donc pas vides.

**MySQL 8.4 et MariaDB 11.4 : le constat ne s'applique pas** (mesuré dans les images Harbor, uid 999 comme le pod) :
aucun compte déverrouillé sans mot de passe ni par `auth_socket`/`unix_socket` (MySQL : `root@%`, `root@localhost` en
`caching_sha2_password`, les trois comptes système verrouillés, aucun greffon de socket chargé ; MariaDB : l'entrypoint
installe en `--auth-root-authentication-method=normal` — `root@localhost`, `root@%`, `healthcheck@{localhost,127.0.0.1,::1}`
en `mysql_native_password` avec mot de passe, le dernier tiré au hasard dans `$DATADIR/.my-healthcheck.cnf` en 0600,
`mariadb.sys` verrouillé, pas de `mysql@localhost` par socket) ; `root` sans mot de passe est refusé (1045) sur
127.0.0.1, `::1` et la socket. Rien n'est changé pour eux ; un test le garde (une image qui l'ouvrirait le rendrait rouge).

**Décision (PostgreSQL).**

1. **Le serveur lit le `pg_hba.conf` de la PLATEFORME**, plus celui du volume : `-c hba_file=/etc/graal-hba/pg_hba.conf`
   dans les `args` du conteneur `database` (une option de la ligne de commande l'emporte sur `postgresql.conf` ET sur
   `postgresql.auto.conf` : un `ALTER SYSTEM SET hba_file` ne le déplace pas). Contenu (`KubernetesManagedDatabaseSchedulerAdapter.pgHbaConf`,
   ASCII) : `local all all`, `host all all 127.0.0.1/32`, `host all all ::1/128`, `host all all all`, **tous en
   `scram-sha-256`** — aucun `trust`, `peer` ni `md5`, aucune ligne `replication` (le mot-clé `all` ne la couvre pas :
   pas de réplication en flux, il n'y en a aucune). La socket Unix est fermée aussi, parce que rien dans le pod n'en
   dépend sans mot de passe (vérifié) : l'entrypoint exporte `PGPASSWORD` pour son serveur temporaire et
   `docker-entrypoint-initdb.d` (l. 357-359 du script de l'image : « required … when '--auth-local=md5' ») — `init.sh`
   de `graal_ro` passe donc ; le conteneur `accounts` se connecte en TCP 127.0.0.1 avec `PGPASSWORD` ; `pg_isready`
   (son attente) ne s'authentifie pas ; les sondes sont des `tcpSocket` ; il n'y a pas de sauvegarde dans le pod.
2. **Comment le fichier arrive : une annotation du gabarit du pod (`graal.systems/pg-hba`), écrite par le kubelet dans
   un volume `downwardAPI` (0444) monté en lecture seule sur `/etc/graal-hba`** — ni ConfigMap (aucun objet nouveau, le
   gabarit n'en rend pas), ni clé du Secret `<dw>-auth` (le Role n'a pas `patch secrets` : une base d'avant n'aurait pas
   pu la recevoir), ni init-container (une image et un processus de plus pour écrire un fichier non secret). Le
   `downwardAPI` est admis par PSA restricted. Le fichier est visible et relisible (`kubectl get sts -o yaml`), et
   l'annotation sert aussi de MARQUEUR du rattrapage (point 4). Limite assumée : qui peut `patch pods` dans le namespace
   peut changer l'annotation du pod vivant (le kubelet réécrit le fichier, relu au prochain redémarrage du conteneur ou
   `pg_reload_conf`) — mais ce droit permet déjà de changer l'image du conteneur, donc tout ; il ne s'agit pas de
   `pods/portforward`.
3. **Bases NEUVES** : en plus, `POSTGRES_INITDB_ARGS="--auth-local=scram-sha-256 --auth-host=scram-sha-256"` — la copie du
   volume naît sans `trust` (défense en profondeur : un volume relu un jour sans le fichier de la plateforme, une
   restauration ailleurs). L'entrypoint passe les `args` à son serveur temporaire : le fichier de la plateforme vaut dès
   l'initialisation.
4. **Bases EXISTANTES : rattrapage au `start`, sans réécrire le volume.** `KubernetesManagedDatabaseSchedulerAdapter.start`
   (appelé en dernier par `POST /datawarehouses/{id}/start`, après TLS, compte de migration et quotas) relit le
   StatefulSet ; si l'annotation manque ou diffère du fichier attendu (`hbaOutdated`), le gabarit du pod est re-rendu —
   volume TLS et conteneur `accounts` seulement si leurs Secrets existent et sont les nôtres, comme `enableTls` — puis
   la mise à l'échelle. Le pod redémarre UNE fois, le volume ne bouge pas ; à jour, rien n'est re-rendu (un `start`
   suivant ne touche que les répliques). Les re-rendus de `enableTls` et `enableMigrationAccount` portent déjà le
   fichier : une base d'avant le TLS ou le compte ne redémarre pas deux fois. MySQL / MariaDB : rien n'est re-rendu.
   **Pourquoi pas une réécriture idempotente de `$PGDATA/pg_hba.conf` avant le serveur** : il faudrait un init-container
   qui monte le volume du client EN ÉCRITURE et modifie ses données ; un `pg_hba.conf` édité à la main par le DBA serait
   écrasé (ou, s'il ne l'est pas, la règle de la plateforme ne tiendrait plus) ; et le superutilisateur pourrait le
   rouvrir (`COPY … TO '<PGDATA>/pg_hba.conf'`) pour le prochain démarrage. Avec `hba_file`, la règle vit hors
   du volume, en lecture seule, et une base rendue au client (restauration hors de graal) garde son fichier d'origine.
   Rien n'est fait au démarrage de graal-api : c'est, comme le TLS, un geste de l'exploitant (`start`). **Conséquence
   (revue de sécurité du 2026-11-12)** : une base en service jamais relancée garde la boucle locale de son volume, en
   `trust`, sans limite de durée — le constat n'est fermé sur un cluster qu'après le `start` de chaque base. Le re-rendu
   reprend aussi la configuration ACTUELLE du pod (image `graal.datawarehouse.managed.images.postgresql`, ressources du
   type d'instance), comme `enableTls` : changer l'image de version majeure se fait toujours avec une migration du
   volume, jamais par ce `start` ; un type d'instance retiré du catalogue fait refuser le `start` (400 nommé + WARN)
   plutôt que démarrer sur le fichier du volume. La présence du fichier est revérifiée sur l'objet relu par le PATCH : un
   `enableTls` ou `enableMigrationAccount` concurrent qui l'a déjà posé n'est pas écrasé.
5. **Effet pour l'exploitant** : un `kubectl exec … psql` dans le pod demande désormais le mot de passe (il est dans
   l'environnement du conteneur : `PGPASSWORD="$POSTGRES_PASSWORD" psql …`). `exec` reste équivalent à tout (il lit
   cet environnement) ; `port-forward` ne l'est plus. Contrat REST : inchangé.

**Preuves** (2026-11-12, poste) : `ManagedDatabaseTemplateComplianceTest#postgresqlNeverTrustsTheLoopback` (avec et sans
TLS : annotation = `pgHbaConf()`, chaque règle en `scram-sha-256`, socket et deux boucles couvertes, aucune
`replication`, ASCII ; volume `downwardAPI` 0444 sur l'annotation ; `hba_file` en tête des `args`, monté en lecture seule
dans `database` seul ; `POSTGRES_INITDB_ARGS` ; jamais `POSTGRES_HOST_AUTH_METHOD`), `#mysqlFamilyHasNoHbaFile` ;
`ManagedDatabaseSchedulerObjectsTest#aStartGivesAnOldPostgresqlThePlatformHbaFile` (apiserver simulé : base arrêtée
rendue sans le fichier → `start` : annotation, volume, `hba_file`, TLS et `accounts` gardés, mêmes Secrets, même
`volumeClaimTemplates`, une réplique ; un second `start` ne re-rend rien) et `#theStartRendersOnlyWhatExists` (sans
Secret `-migrate`, pas de conteneur `accounts` ; MySQL : gabarit inchangé) ;
`ManagedDatabaseLoopbackAuthContainersTest` (Testcontainers, images Harbor, uid 999, `args`, variables et annotation pris
du StatefulSet RENDU) — PostgreSQL neuf : `psql -w` depuis le conteneur sur 127.0.0.1 et la socket, `postgres` et
`graal_ro` sans mot de passe → « no password supplied », avec → accepté, mauvais → « password authentication failed » ;
`SHOW hba_file` = celui de la plateforme, 4 règles, 0 hors scram ou en erreur ; le fichier du volume sans `trust` ;
`graal_ro` créé par `init.sh` par la socket et toujours en lecture seule ; le script `accounts` pose `graal_migrate`
(TCP, mot de passe), qui crée et écrit une table ; `pg_isready` répond. PostgreSQL d'avant (volume initialisé comme
avant, puis serveur relancé sur le MÊME volume avec le nouveau gabarit) : avant, `postgres` sans mot de passe sur
127.0.0.1 → ACCEPTÉ ; après, refusé (127.0.0.1 et socket, `postgres` et `graal_ro`), le fichier du volume non réécrit
(toujours `trust`, plus lu), les données d'avant relues, `graal_ro` vert. MySQL 8.4 et MariaDB 11.4 : aucun compte
ouvert, `root` refusé sans mot de passe sur 127.0.0.1, `::1` et la socket. `ManagedDatabaseTlsK3dLiveTest` étendu,
**vert sur k3d `graal-rt` le 2026-11-12** (`dev/smoke/entrepots-tls-k3d.sh graal-rt`, 03:25:49 → 03:31:53, namespace
jetable `graal-dwh-tls-bac600` PSA restricted, vrai adaptateur sous le Role `graal-scheduler` + statefulsets/PVC) : par
`kubectl port-forward` (arrivée sur 127.0.0.1 dans le pod), sans mot de passe — PostgreSQL `postgres` et `graal_ro` :
« The server requested SCRAM-based authentication, but no password was provided » ; MySQL et MariaDB `root` et
`graal_ro` : 1045 « Access denied … (using password: NO) » ; l'ANCIEN mot de passe de `graal_migrate` est désormais refusé
aussi par le port-forward pour les trois moteurs (le « piège » du passage précédent). PostgreSQL d'avant le fichier
(pg_hba.conf du volume remis à celui de l'image, gabarit rendu sans `hba_file`) : `postgres` sans mot de passe →
**ACCEPTÉ** (constat reproduit) ; puis `start` de l'adaptateur → gabarit re-rendu, rollout, `postgres`, `graal_ro` et
`graal_migrate` sans mot de passe refusés, `SHOW hba_file` = `/etc/graal-hba/pg_hba.conf`, 0 règle hors scram,
`graal_ro` par le chemin épinglé de graal-api (verify-full, TLSv1.3), conteneurs `database` + `accounts`, MÊME volume
(`pvc-bfaf9493…`). TLS, migration du lot 1 et compte de migration : inchangés et verts. Démontage vérifié.
**Trouvé en le prouvant** : (1) `scale` patchait par la ressource de l'élément LISTÉ, qui rejoue la version lue au
listage : juste après le re-rendu, le contrôleur écrit le statut du rollout et les six reprises de `editWithRetry`
retombaient en 409 — `scale` re-lit désormais par nom à chaque reprise ; (2) sur ce poste partagé, `/tmp/graal-dw-pins`
(répertoire des certificats épinglés, 0700) appartient à l'autre compte : le script pose un `java.io.tmpdir` à lui.

**Ce qui n'est pas vérifié** : dev et prod (attend le déploiement, puis un `POST /datawarehouses/{id}/start` de chaque
base PostgreSQL gérée existante, `client360-analytics-graal` comprise — à rejouer : `kubectl -n graal-client360 port-forward
pod/<dw>-0 15432:5432` puis `psql -w "host=127.0.0.1 port=15432 user=postgres dbname=graal sslmode=require"` doit
répondre « no password supplied ») ; une base créée par une image PostgreSQL d'une autre version majeure que 17 (les
options sont les mêmes depuis 10) ; un client `md5` (aucun : PostgreSQL 17 chiffre en scram par défaut, et les trois
comptes sont posés par lui).

## Addendum du 2026-12-16 — montée de majeure PostgreSQL (`POST /datawarehouses/{id}/upgrade`)

**Demande** : PostgreSQL 18 partout (décision du propriétaire, 2026-12-16). La cible est UNE configuration : la majeure de
`graal.datawarehouse.managed.images.postgresql` (base gérée) ou `graal.datawarehouse.managed.zalando.default-version` (cluster
adopté, défaut 18). Rien n'est codé en dur dans le code, et changer cette configuration ne touche JAMAIS une base existante :
un volume de majeure N ne démarre pas sous un serveur N+1 (`database files are incompatible with server`). Le gabarit re-rendu
d'un StatefulSet existant (`start`, `enableTls`, `enableMigrationAccount`) garde donc l'image et le `PGDATA` déjà posés.

**Décision.** Une opération explicite, `POST /datawarehouses/{id}/upgrade` (droit `/datawarehouse/edit`, 202, sans corps),
monte la majeure d'UNE base à la fois. Deux voies, selon qui tient la base :

1. **Cluster adopté (ADR 0119), promu** : graal patche `spec.postgresql.version` et `spec.dockerImage` du CR ; l'opérateur
   fait le `pg_upgrade` (son mode de montée de majeure doit être `manual` ou `full`). Refusée (409
   `DATAWAREHOUSE_UPGRADE_REFUSED`) : encore en standby (sa majeure est celle de sa source), sans archive propre
   (`adopt.backup_secret`), arrêté (l'opérateur monte des pods qui tournent), déjà à la cible.
2. **Base gérée (StatefulSet, image officielle)** : une copie LOGIQUE vers un nouveau répertoire du MÊME volume, jouée par un
   Job dans le namespace du client (`ManagedPostgresUpgrade`) :
   - `stopping` : le StatefulSet passe à 0 réplique (annotations `graal.systems/upgrade-*`) ; tant qu'un pod de la base existe,
     rien d'autre (volume RWO, et un second serveur ne doit jamais ouvrir un répertoire déjà ouvert) ;
   - `copying` : le Job (PSA restricted, sans jeton, sans port, sans Secret, sans réseau) a trois conteneurs. `precheck` (la
     source est bien de la majeure annoncée, la place suffit pour une seconde copie, un `pgdata<N>` d'un essai interrompu —
     repéré par SON marqueur — est retiré, jamais un autre répertoire) ; `old-server` (init container « sidecar », image
     d'avant) ouvre l'ancien `pgdata` sur un SOCKET UNIX du pod (`listen_addresses` vide, aucun autre client) ; `copy` (image de
     la cible) initialise `pgdata<N>` avec le même encodage et les mêmes collations, rejoue `pg_dumpall` (rôles, mots de passe
     hachés, bases, droits) dans un second serveur sur un autre socket, COMPARE les deux (rôles, objets par genre, nombre
     de lignes de chaque table de chaque base) et ne pose le marqueur `.ok` qu'après `ANALYZE` et arrêt propre ;
   - bascule : seulement si le Job a réussi, image des deux conteneurs et `PGDATA=…/pgdata<N>`, une réplique ; l'ancien répertoire
     N'A JAMAIS ÉTÉ MODIFIÉ (hors un `postmaster.pid` périmé retiré), et `graal.systems/previous-image` /
     `previous-pgdata` disent de quoi revenir en arrière ;
   - `failed` : la base reste ARRÊTÉE sur son ancienne majeure ; un nouvel appel relance (Job et copie partielle retirés), un
     `start` abandonne la montée et rend l'ancienne base.

   L'état se lit par `GET` (`starting` pendant la copie, `failed` si elle a échoué). La machine à états vit dans les annotations
   du StatefulSet, pas en base : graal-api peut redémarrer, un nouvel appel reprend. Chaque instance suit la copie qu'elle a
   lancée (`upgrade.poll-seconds`, `follow-hours`) et met la ligne à jour à la bascule (`version`).

**Pourquoi une copie logique, et pas `pg_upgrade --link`.** Une image officielle ne porte que les binaires de SA majeure et
l'exploitant ne publie aucune image qui porte les deux (il faudrait la construire, la signer, la tenir à jour à chaque
majeure). Un second volume est exclu : le Role du client ne donne pas `create persistentvolumeclaims`, et un StatefulSet ne
change pas son `volumeClaimTemplates`. La copie logique n'utilise que des images déjà là et des droits déjà demandés (`jobs`,
`pods`, `statefulsets patch`). Son prix : l'arrêt dure le temps de la copie, et il faut de la place pour une seconde copie sur
le volume (le `precheck` refuse AVANT toute écriture).

**Ce que cette voie ne couvre pas** : ce que `pg_dumpall` ne porte pas. Les réglages posés par `ALTER SYSTEM`
(`postgresql.auto.conf` du volume d'avant) ne sont PAS repris par la copie : à rejouer sur la nouvelle base si on en avait. Une
extension absente de l'image de la cible fait échouer la restauration (visible dans le journal du Job, avant toute bascule).

## Ce qui ferait changer d'avis — ajout du 2026-12-16

- **Migrer les bases gérées vers le mécanisme de l'opérateur** (CR Zalando, ADR 0119) est la bonne cible : il sait monter la
  majeure sur place, sauvegarder (WAL-G) et assurer la haute disponibilité, trois choses que le StatefulSet de ce lot ne fait
  pas. Cette voie-ci reste le chemin pour les namespaces sans opérateur, et le pont tant qu'une base n'a pas migré.

## Ce qui ferait changer d'avis

- Un opérateur de bases (Zalando, MariaDB Operator) disponible dans les namespaces des clients : il apporterait
  sauvegarde et haute disponibilité, et un entrepôt deviendrait une ressource de l'opérateur plutôt qu'un StatefulSet.
- Un besoin d'entrepôt géré sans cluster client : il faudrait un namespace de données de la plateforme, hors `graal-run`.
