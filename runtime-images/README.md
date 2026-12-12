# runtime-images/ — images des workloads utilisateurs

Les images que tirent les pods de `graal-run` : jobs, init-containers du graphe de run,
espaces de travail, serving, streams et le sidecar `guard`. Catalogue cible :
`docs/design/orchestrateur-runs.md` §3.27.

## Conventions (toutes les images)

| Règle | Comment elle est tenue |
|---|---|
| Non-root par défaut | `USER 10001:10001` **numérique** (le kubelet vérifie `runAsNonRoot` sans lire `/etc/passwd`). Seule exception : `jupyter` (10001:100, groupe `users` de docker-stacks, voir sa section) |
| `FROM` épinglé | `tag@sha256:…` — tag lisible ET digest. Les 25 références `tag@digest` (24 digests distincts) ont été re-résolues par `crane digest` le 2026-09-28, deux fois (la seconde vers 04:40, après les correctifs) : toutes identiques |
| PID 1 | `tini` en `/usr/bin/tini` (§6.4), dans l'`ENTRYPOINT` de chacune des 33 images (écrit, jamais seulement hérité) : relais de SIGTERM au groupe (`-g`), récolte des zombies, code de sortie de l'enfant |
| `curl` présent | init `unseal`, script `s3-credentials` (§6.3). Installé à version exacte (`apk`/`apt`), ou **hérité du socle et vérifié au build** : version exacte lue dans la base dpkg (`dpkg-query`) ou apk (`/lib/apk/db/installed`), puis `curl --version` exécuté — jupyter, spark-py, code-server, superset (dpkg), metabase, grafana (apk). Deux images héritent de curl sans ce contrôle, parce que leur smoke le prouve déjà et qu'il est passé sur le Dockerfile actuel, avant la panne puis après la remise en service : `flink` (son build exécute curl pour ses cinq jars ; smoke `curl --version` sous `set -euo pipefail`) et `pulsar` (smoke : `curl` lancé DANS le conteneur contre l'API d'administration). Les smokes vérifient curl avec `set -e` : une forme `sh -c 'curl --version \| head -1; …'` sans `set -e` passait en silence sans curl (rejoué : rc=0), corrigée dans ceux de superset, metabase, grafana et code-server |
| Paquets épinglés | `apk`/`apt` à la version exacte (ou, pour un paquet déjà dans le socle, figé par son digest et vérifié au build : curl ci-dessus, tini de jupyter et spark-py) ; pip : **toutes** les images qui installent des paquets Python le font par un verrou complet à empreintes, `--no-deps --require-hashes --only-binary=:all:` puis `pip check` (familles Python et Beam, python, spark-py, mlserver, torchserve, jupyter) |
| Aucun téléchargement non vérifié | tout binaire, archive ou jar récupéré au build est contrôlé par `sha256sum -c` (sha512 publié par Apache pour Zeppelin) ; les jars Maven contre une liste exacte (`lib.sha256`, `repo.sha256`) ; **aucun code Maven exécuté avant vérification** : les plugins de `liquibase` et `beam-java` (`plugins.sha256`) et tout le dépôt de `jvm-builder` (`repo.sha256`) sont posés par `curl` et vérifiés avant le premier `mvn` |
| Aucun secret, aucun `latest` | vérifié ; `gitleaks` au commit |
| Rien qui exige root à l'exécution | les entrypoints amont qui font `su-exec`/`gosu`/`chown` au démarrage sont remplacés (envoy, flink, metabase, rstudio, tfserving, jvm…) |
| `readOnlyRootFilesystem` | écritures dans `HOME`, `/tmp` et `/workspace` seulement ; les smokes tournent en `--read-only` avec des tmpfs sur ces trois chemins. Exceptions : `pulsar` (données sous `/pulsar/data`, le volume du StatefulSet) et le `pip3 install` nu de `python` (rootfs inscriptible, contrat legacy) |
| Aucune racine eMudhra dans un magasin Java | tout JRE/JDK d'une image (archive, paquet ou amont) : retrait par motif puis garde qui fait échouer le build (CVE-2026-114820, section « Racines eMudhra retirées des magasins Java ») ; une nouvelle image JVM reprend le même `RUN`. trivy ne voit pas ces JRE |
| `/tmp` exécutable | Iceberg, Parquet (zstd-jni), Netty y extraient des `.so` : un `emptyDir` convient, un tmpfs `noexec` fait échouer l'écriture (« failed to map segment from shared object ») |

Chaque image a son `runtime-images/<nom>/smoke.sh [image]` : `docker run --rm
--cap-drop=ALL --security-opt=no-new-privileges` **sans `--user`** (on prouve
l'identité PAR DÉFAUT : `id -u` = 10001), PID 1 = tini, `curl`, puis une commande
représentative du runtime — un vrai calcul, ou le serveur démarré et une réponse HTTP.
Il se termine par « SMOKE OK » (ou « SMOKE <nom> OK »), et échoue sinon.

```
docker build -t graal-rt-test/<nom>:<tag> runtime-images/<nom>/
runtime-images/<nom>/smoke.sh graal-rt-test/<nom>:<tag>
```

**Publication** : un Trigger Tekton par dossier ; `pytorch-gpu` et `tensorflow-gpu` vont dans le projet Harbor **PRIVÉ** `graal-runtime-gpu` (licences NVIDIA, voir « Licences à connaître »), tous les autres dans le projet public `graal-runtime`,
sur push de `main` touchant `runtime-images/<nom>/`, vers
`registry.example.com/graal-runtime/<nom>:<SHA du commit>`. **Tags de SHA
seulement** : les tags lisibles du tableau (`toolbox:3.21`, `flink:1.20.5`…) sont ceux
des essais locaux (`graal-rt-test/…`) et ceux que vise le chart. Seul le pont de secours
`dev/push-images.sh --runtime` pousse des tags lisibles, et seulement pour les cinq
images historiques (python, spark-py, toolbox, jupyter, code-server). Projet Harbor
**public** : pousser, c'est redistribuer — voir « Licences à connaître ».

## UID arbitraire (OpenShift)

Convention du 2026-10-10 (registre F9.5). Sous OpenShift, la SCC `restricted-v2` impose un uid
tiré de la plage du namespace (ex. 1000680000), absent de `/etc/passwd`, avec le **gid primaire 0**
(plus un `fsGroup`) : seuls les droits du GROUPE s'appliquent. Donc, sur les seuls chemins que
l'image écrit (HOME, `/workspace`, `/models`, `/opt/flink/{conf,log,usrlib}`, `/opt/spark/{work-dir,conf}`,
`/var/lib/kafka`, `/pulsar/{data,conf,download,packages-storage}`, site-packages et `/usr/local/bin`
de `python`, `/home/jovyan` et `/opt/conda` de `jupyter`) : fichiers en **10001:0**, puis
`chmod -R g=u`, dans le MÊME `RUN` que le `chown` (aucune couche dupliquée ; options courtes, que
BusyBox accepte). `USER` numérique inchangé (`10001:10001`, `10001:100` pour jupyter) : sur un
Kubernetes standard le chart garde `runAsUser`/`runAsGroup` 10001 et le propriétaire 10001 garde ses
droits. `ENV HOME=…` reste obligatoire : un uid sans entrée passwd n'a pas de HOME. `trino`
(1000:1000) n'est pas touché : tout ce qu'il écrit est monté (`/data/trino` et `/tmp` en emptyDir,
`/etc/trino` en ConfigMap). Preuve : `dev/k3d/platform/checks/openshift-uid-arbitraire.sh`.

## État au 2026-09-28

Quatre familles (socle, JVM, Python, services) ont construit et testé leurs images en
parallèle sur ce poste. **Docker Desktop est tombé vers 01:20** (disque Windows `C:` plein,
disque de données de Docker en `emergency_ro`) ; les deuxième et troisième passages
(04:45, 05:00) ont corrigé la revue et prouvé hors Docker ce qui pouvait l'être.

**Remise en service (10:15–11:10)** : Docker 29.8.0, `C:` à 30 %, 396 Go libres dans la VM.
Les 33 images d'alors construites et passées à leur `smoke.sh` : 31 OK, 2 en échec (knime,
python-ml-gpu). **Quatrième passage (11:15–12:10, puis 19:33–19:55 après une coupure de
session)**, sur décision de Vincent (« tout doit fonctionner ») :
- knime rétrogradé en **5.8.4** (dernière série avec l'exécution batch) ;
- python-ml-gpu **scindée** en `pytorch-gpu` et `tensorflow-gpu` (un framework profond par
  image : TensorFlow puis triton dans un même processus = erreur de segmentation) ;
- zeppelin : plus aucune socket hors de la boucle locale (dans l'image, sans NetworkPolicy) ;
- `--flink_submit_uber_jar` reporté dans la fiche §3.22.

Puis les **34** dossiers reconstruits et **tous** leurs smokes rejoués le 2026-09-28 entre
19:33 et 19:55 (cache compris ; rien de poussé, aucun `docker builder prune`).

| État | Images | Nombre |
|---|---|---|
| **fait** — construite et SMOKE OK le 2026-09-28 (19:33–19:55) | python, spark-py, toolbox, lowcode, unit-guard, jupyter, code-server, jvm, flink, flink-beam, hadoop, liquibase, beam-java, beam-python, jvm-builder, knime, dask, ray, python-ml, pytorch-gpu, tensorflow-gpu, mxnet, dbt, airflow, kafka, pulsar, mlserver, tfserving, torchserve, rstudio, superset, metabase, grafana, zeppelin | 34 |

Passe GPU réelle (`SMOKE_GPU=device=1`, seconde RTX 5060 Ti du poste, pilote 595.79) :
**tensorflow-gpu OK** (entraînement et convolution sur GPU, xgboost `device=cuda`) ;
**pytorch-gpu OK (torch sur sm_120, convolution cuDNN, `torch.compile` par triton, xgboost `device=cuda`)**. Elle a trouvé deux défauts que le smoke sans GPU ne pouvait pas
voir (cuSOLVER introuvable par TensorFlow, compilateur C absent pour `torch.compile`),
corrigés.

Défauts trouvés par ces builds, corrigés (détail dans les notes par image) :
- dans les smokes : rstudio (agent navigateur, faux échec sous `pipefail`), hadoop,
  liquibase et knime (sortie ou erreur avalée), flink-beam (`--flink_submit_uber_jar`) ;
- dans les images : liquibase (`LiquibaseLauncher`), superset (`/login/` ne lisait pas
  REMOTE_USER), jvm-builder (dépôt illisible par 10001), beam-java et jvm-builder (tri
  dépendant de la locale), flink-beam (répertoire courant en lecture seule pour `boot`),
  hadoop et zeppelin (archive.apache.org à ~100 Ko/s), knime 5.8.4 (Chromium au chargement
  d'un workflow, zone OSGi dans un HOME noexec, polices), zeppelin (ports RPC),
  tensorflow-gpu (cuSOLVER), pytorch-gpu (compilateur C).

Aucune attente de smoke n'a été relâchée. Plusieurs ont été ajoutées ou rendues
bloquantes :
- rstudio : `client_init` = 200 ;
- liquibase, hadoop : l'étape échoue en nommant la cause ;
- knime : sans workflow, code 2 et refus explicite ;
- zeppelin : toutes les sockets sur la boucle locale ;
- variantes GPU : le framework absent doit être ABSENT.

Lot L12 (2026-10-10/11) : `sas` est fait (moteur graal-sas, [ADR 0052](../docs/adr/0052-programmes-sas-sans-licence.md)) et
`yarn-bridge` s'ajoute (pont YARN, [ADR 0054](../docs/adr/0054-pont-yarn-une-application-un-run.md)) ; `sas-spark`
et `code-server-sas` (§3.27, `port-sas.md`) ne sont pas faits : PROC SQL passe par DuckDB dans le même pod,
sans Spark, et l'éditeur SAS de l'espace de travail n'a pas été demandé.

## Remise au vert du 2026-10-15

Les builds Tekton de `main` (8e9a0703) ont échoué en masse. Trois causes, mesurées sur les
PipelineRun de la CI ; chaque image touchée a été reconstruite (`docker build`), passée
à son `smoke.sh` et scannée (Trivy 0.69.1, `--severity CRITICAL`, `.trivyignore.yaml` appliqué) :
**0 CRITICAL restant** sur toutes.

| Cause | Images | Correctif |
|---|---|---|
| Épinglage apt disparu (mise à jour de sécurité Debian 13 / Ubuntu) | airflow, dask, dbt, mlflow, mlserver, python-ml, unit-guard, ray, torchserve (`curl` `+deb13u5` → `+deb13u7`) ; knime, rstudio, jvm-builder, beam-java, jvm, liquibase, hadoop, yarn-bridge, llm-cpu (`curl` `ubuntu10.15` → `ubuntu10.16`) ; knime aussi `libx11-6`, `libfreetype6` ; tfserving (`curl` `ubuntu1.29` → `ubuntu1.30`) | réépinglé à la version courante exacte (`apt-cache policy` au digest du FROM) |
| CVE CRITICAL, scan bloquant | flink, flink-beam | Iceberg 1.11.0 → **1.12.0** (`iceberg-aws-bundle` ombre netty 4.2.18) |
| | hadoop, yarn-bridge | SDK AWS `bundle` 2.35.4 → 2.55.10 ; jars netty 4.1.127 → 4.1.139 et bouncycastle 1.82 → 1.86 remplacés à l'identique (`remplacements.sha256`) ; webapp « catalog » et timeline v2 (serveurs YARN) retirées |
| | beam-java | `netty-bom` 4.1.132 → 4.1.139 (`lib.sha256` mis à jour) |
| | pulsar | socle 4.0.13 → **4.0.14** (netty, async-http-client, bcprov corrigés en amont) |
| | code-server | socle 4.138.0 → **4.141.0** (proxy-addr) ; `fixuid` supprimé (Go 1.20) ; `shell-quote` 1.11.0 posé dans VS Code (sha256) ; openssh-client : exception datée |
| | superset | PyJWT 2.14.0 dans le venv (roue à empreinte, `pip check`) ; `linux-libc-dev` purgé (en-têtes) |
| | mxnet | `libgnutls30`, `libssl3`, `openssl` montés à la version Debian 12 courante (socle python:3.8 gelé) |
| | beam-python, knime, jvm-builder | **exceptions datées** (30 jours, restreintes par chemin) : aucune version corrigée installable — serveur de jobs Beam « fat » (2.77.0 encore en netty 4.1.133), KNIME 5.8.4 figée, dépôt de compilation imposé par le pom de lowcode |
| OOM Tekton | jupyter (`sbom`, syft) | limite du pas `sbom` de `graal-supply-chain` 4Gi → 8Gi (plafond du LimitRange) |
| | jvm-builder (`build-and-push`, Kaniko déjà à 8Gi) | le RUN d'amorçage coupé en deux (téléchargement, puis compilation) : OOM reproduit hors cluster avec Kaniko v1.23.2 sous 8 Go, disparu après coupure |

Non touchées volontairement : `pytorch-gpu` et `tensorflow-gpu` (curl périmé aussi).

**Suite du même jour (branche `fix/exceptions-expirantes`)** — chaque image : `docker build`,
`smoke.sh` et Trivy 0 CRITICAL ; Kaniko v1.23.2 rejoué hors cluster pour les deux dernières lignes :

| Image | Correctif |
|---|---|
| zeppelin | curl réépinglé ; mina-core 2.0.7 → 2.0.31, bouncycastle 1.80 → 1.86, jersey 3.1.9 → 3.1.10 remplacés dans `lib/` (`remplacements.sha256`) ; exceptions datées pour jackson-mapper-asl 1.9.13 (sans correctif ; jar retiré de l'image le 2026-11-11, exception levée) et jinjava 2.4.0 fondu dans l'interpréteur sh |
| jvm-builder | le gabarit Flink de lowcode ne tire plus `hadoop-client`, `hadoop-aws` ni `flink-test-utils` (code généré : API Table seule) : `repo.sha256` régénéré, 2468 → 2057 fichiers, image 1,67 → 0,83 Go ; exceptions netty 4.1.127, SDK AWS, bcprov, ZooKeeper retirées. Un job Flink S3 GÉNÉRÉ par lowcode compile hors ligne dans l'image (`--network none`, racine RO, uid 10001) |
| hadoop | OOM Kaniko (PipelineRun runtime-hadoop-fhkpl, après #109) : une seule étape, l'archive allégée et corrigée dans une couche, le SDK AWS (720 Mo) seul dans la sienne. Avant : OOMKilled sous 8 Go ; après : OK sous 6 Go |
| yarn-bridge | même remède (RUN Hadoop identiques à hadoop) ; l'étape de compilation n'extrait de l'archive que les jars |

## Racines eMudhra retirées des magasins Java (CVE-2026-114820, 2026-11-11)

CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
eMudhra sont compromises ; toute JVM qui fait confiance aux racines emSign accepte un certificat forgé.
Versions touchées : ≤ 27.0.1.0.2, 25.0.5.0.2, 21.0.13.0.2, 17.0.21.0.2, 11.0.32.1, 8u504 — donc TOUS
les JRE de ce dossier. **trivy ne voit pas un JRE posé par archive** (Temurin, Zulu, Corretto, JRE
livré par KNIME) : aucun rapport ne le signalait. Geste de https://openjdk.org/emudhra, même recette
que `backend/Dockerfile` (#801), dans chaque Dockerfile concerné : retrait **par motif** (alias OU
sujet `emudhra|emsign|AAA Certificate Services` — les alias diffèrent d'un JRE à l'autre :
`cn_emsign_root_ca__g1,…[jdk]` chez Temurin 17+, `cn=emsign_root_ca_-_g1,…` chez Temurin 11,
`emsignrootcag1 [jdk]` chez Corretto, `_,cin,…cnemsign_root_ca__g1 [jdk]` dans le JRE de KNIME),
puis **garde** : le build échoue si le magasin est illisible ou s'il y reste une entrée. Root le
temps du `RUN`, l'`USER` d'origine ensuite. À retirer image par image quand son JRE portera JDK-8395690.

Inventaire mesuré dans les images **épinglées** par `deploy/graal/values*.yaml` (Harbor
`graal-runtime`, tirées le 2026-11-11 ; « magasin » = le `cacerts` réellement ouvert par la JVM,
lien résolu ; aucun `-Djavax.net.ssl.trustStore` posé par une image ni par le chart). La recette a
d'abord été rejouée DANS chacune des 22 images épinglées (`docker run --user 0`, garde OK, comptes
ci-dessous), puis chaque Dockerfile modifié construit (Docker 29.8.2, cache local : les couches amont
et leurs épinglages apt/apk n'ont PAS été retirés) et passé à son `smoke.sh` :

| Image | JRE (épinglé) | Magasin(s) | Entrées avant → après | Preuve locale (2026-11-11) |
|---|---|---|---|---|
| `jvm` | Temurin 21.0.12.1+1 | `/opt/java/openjdk/lib/security/cacerts` | 118 (4 emSign) → 114 | `docker build` (garde passée) → 114, 0 eMudhra ; `smoke.sh` OK |
| `liquibase` | Temurin 21.0.12.1+1 | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `beam-java` | Temurin 17.0.20.1+1 | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `beam-python` (deux épinglages) | Temurin 17.0.20.1+1 (recopié de `eclipse-temurin`, retrait dans l'étape `jre`) | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `flink` | Temurin 17.0.20.1+1 (socle `flink`) | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `flink-beam` | Temurin 17.0.20.1+1 (étape `jre` ; le JRE du socle flink n'est pas recopié) | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK (avec les flink et beam-python reconstruits) |
| `kafka` | Temurin 21.0.11+10 (socle `apache/kafka`, Alpine) | idem | 144 (4) → 140 | `docker build` → 140, 0 ; `smoke.sh` OK |
| `spark-py` | Temurin 17.0.19+10 (socle `apache/spark`) | idem | 144 (4) → 140 | `docker build` → 140, 0 ; `smoke.sh` OK |
| `hadoop` | Temurin 11.0.32.1+1 | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `yarn-bridge` (deux épinglages) | Temurin 11.0.32.1+1 | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `zeppelin` | Temurin 11.0.32.1+1 | idem | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `metabase` | Temurin 25.0.4+7 (socle, Alpine) | JRE **et** `/etc/ssl/certs/java/cacerts` (Alpine) | 118 (4) → 114 ; 123 (4) → 119 | `docker build` → 114 et 119, 0 ; `smoke.sh` OK |
| `pulsar` | Amazon Corretto 21.0.12.12.1 (`/opt/jvm`) | `/opt/jvm/lib/security/cacerts` | 160 (7 emSign + AAA) → 152 | `docker build` → 152, 0 ; `smoke.sh` OK |
| `knime` (deux épinglages) | Temurin 17.0.5+8 livré par KNIME (`org.knime.binary.jre…17.0.5.20221116/jre`, retrait dans l'étape `fetch`) | son `lib/security/cacerts` | 144 (4 emSign + AAA) → 139 | `docker build` complet **en échec, sans rapport** : `ca-certificates=20260816ubuntu0.24.04.1` n'existe plus (Ubuntu publie `…24.04.2`, magasin système, traité à part). Preuve minimale : image knime épinglée + le `RUN` exact du Dockerfile → 139, 0 ; `smoke.sh` OK |
| `trino` (plateforme) | Temurin 25.0.3+9 de l'amont (`/usr/lib/jvm/jdk-25.0.3+9`) | JDK **et** `/etc/pki/ca-trust/extracted/java/cacerts` (UBI) | 144 (4) → 140 ; 146 (4) → 142 | `docker build` (`BASE=trinodb/trino@sha256:db58cc93…`) → 140 et 142, 0 ; `smoke.sh` OK |
| `jvm-builder` (jamais publiée) | Temurin 17.0.20.1+1 (socle `maven:3.9.16-eclipse-temurin-17-noble`) | `/opt/java/openjdk/lib/security/cacerts` | 118 (4) → 114 | `docker build` → 114, 0 ; `smoke.sh` OK |
| `torchserve` | épinglée : `openjdk-21-jre-headless` Debian 21.0.13+9 (`/etc/ssl/certs/java/cacerts`, 150 dont 4 emSign + AAA) ; Dockerfile actuel (#799) : Zulu 21.0.13.0.3 | archive Zulu : 106 entrées, **0** eMudhra, 0 AAA (lu dans l'archive vérifiée) | — (Dockerfile non modifié) | l'épinglage de `deploy/graal` pointe encore l'image d'AVANT #799 |

Sans JVM (rien à faire) : airflow, code-server, dask, dbt, dlt, edge-registry, grafana, hadoop-assess,
image-builder, jupyter, kdc, llm-cpu, lowcode, mlflow, mlserver, mxnet, polars-duckdb, python,
python-ml, ray, sas, superset, tfserving, toolbox, unit-guard (et les deux images GPU, privées, non
tirées : aucun JRE dans leur Dockerfile). `rstudio` porte un `/etc/ssl/certs/java/cacerts` (121
entrées dont 4 emSign) **sans aucune JVM** : magasin orphelin, laissé tel quel.

Hors de ce geste : le magasin SYSTÈME (`/usr/share/ca-certificates`, `/etc/ssl/certs`,
CVE-2026-114406) est traité à part. Conséquence pour `kafka` : son entrypoint garde
`/__cacert_entrypoint.sh` de Temurin, qui, SI `USE_SYSTEM_CA_CERTS` est posé, recopie le magasin
système dans celui de la JVM (non posé par le chart).

⚠️ « AAA Certificate Services » (Comodo, ancêtre de USERTrust) est retirée avec les racines emSign,
comme dans graal-api : présente dans pulsar (Corretto) et knime, absente des Temurin récents. Les racines USERTrust
autosignées restent dans ces magasins ; une chaîne qui n'aurait QUE l'AAA comme ancre échouerait
désormais (effet sur un vrai serveur Sectigo NON mesuré).

## Catalogue Iceberg `graal` par le nom (lot 0, 2026-10-19)

Tous les moteurs lisent et écrivent les tables du catalogue Iceberg `graal` du locataire **par leur
nom**, sans chemin S3 ni clé. La configuration ne vient pas des images mais du **run** : l'init-container
`pull-secrets-and-files` écrit la source unique `/workspace/secrets/iceberg.json` (adresse de la façade
REST de graal-api + jeton DU RUN, ADR 0029 ; `properties` = propriétés de catalogue REST Iceberg) et ses
traductions, générées par `jq` (`catalog/spark.conf`, `catalog/.pyiceberg.yaml`, `catalog/flink.sql`).
Détail, preuves et limites : `docs/handoff/catalogue-moteurs.md`.

| Moteur (image) | Ce que le run pose | Usage |
|---|---|---|
| Spark local et distribué (`spark-py`), hive, sqoop | `--conf spark.sql.catalog.graal.*`, `spark.sql.defaultCatalog=graal`, extensions Iceberg, `default-namespace` = schéma du locataire (driver ET exécuteurs) | `spark.table("ventes")`, `df.writeTo("ventes").append()`, `spark.sql("SELECT … FROM ventes")` |
| Python, notebook (`python`, `jupyter`), dask, ray, dbt | `PYICEBERG_HOME` (`.pyiceberg.yaml`, `default-catalog: graal` ; le jeton reste dans un fichier 0600), module `graal` sur `PYTHONPATH` | `graal.read_table("ventes")`, `graal.write_table(df, "ventes")`, `graal.read_table_dask("ventes")`, `pyiceberg.catalog.load_catalog()` |
| Flink (`flink`) | `GRAAL_FLINK_CATALOG_SQL` (`CREATE CATALOG graal WITH (…)`) | `tEnv.executeSql(Files.readString(Path.of(System.getenv("GRAAL_FLINK_CATALOG_SQL"))))` puis `tEnv.useCatalog("graal")` |

Images qui embarquent pyiceberg **0.12.0** et son correctif de la signature distante
(`patch_pyiceberg_signer.py`, prouvé au build par `test_signer_race.py`, copies identiques) : `python`,
`spark-py`, `sas`, **`dask`, `ray`, `jupyter`** (ces trois depuis le 2026-10-19). Flink : Iceberg
**1.11.0** comme Spark et Trino 483 (`iceberg-flink-runtime-1.20`), SDK AWS d'`iceberg-aws-bundle` 1.12.0
(aucune classe d'Iceberg dedans ; la 1.11.0 ombrait netty 4.2.13, CRITICAL) et `apache-client` 2.54.17. Sans pyiceberg :
`python-ml` (tensorflow, pytorch, xgboost : le module `graal` y est écrit mais `catalog()` lève
`ImportError`), `mxnet`, `rstudio`, `code-server`.

## Tableau des images

Licence : seulement ce qui n'est **pas** Apache/MIT/BSD (détail dans « Licences à
connaître »). « — » = rien à signaler au-delà des paquets de l'OS.

| Image (dossier:tag) | Nom logique (§3.27) | Base épinglée | uid:gid | Taille | Smoke | Licence à signaler | Statut |
|---|---|---|---|---|---|---|---|
| `toolbox:3.21` | `toolbox`, `bash` | `alpine:3.21` (3.21.8) | 10001:10001 | 193 MB | OK, 23/23 (re-testée) : jq, rootfs figé, runtime `bash` §3.2, init `unseal` §6.4 contre un faux graal-api, `tini-static` et `busybox.static` lancés dans une image étrangère (SIGTERM → 143) | bash GPL-3.0 ; **busybox-static GPL-2.0-only, copié dans les pods** ; ca-certificates MPL-2.0 | fait |
| `kdc:1.21.3` | KDC géré d'un locataire (ADR 0114 révisée) | `alpine:3.21` (3.21.8) | 10001:10001 | 20 MB | OK (2026-11-08, `runtime-images/kdc/smoke.sh`, 8/8) : `--read-only`, `--cap-drop=ALL`, kinit par mot de passe dérivé, ticket de service au kvno, keytab dérivée acceptée, base identique après redémarrage, deux realms isolés, principal réservé refusé ; **PKINIT (KG2a, 2026-11-08, 16/16)** : `krb5-pkinit=1.21.3-r0`, `GRAAL_KDC_PKINIT=1`, autorité dérivée dans le pod, principal `sso` sans clé, `kinit -X` prouvé par `KdcPkinitTest` | krb5 MIT ; bash GPL-3.0 ; openssl Apache-2.0 | fait (local) — non publiée |
| `python:3.11` | `python` | `python:3.11-slim-bookworm` | 10001:10001 | 688 MB | OK, 16/16 (verrou pip à empreintes) : pyiceberg écrit puis relit une table v2, MLflow (métrique, modèle pyfunc rechargé), roue installée hors ligne par `pip3 install --user` en rootfs figé, `pip3 install` nu en rootfs inscriptible | Python PSF-2.0 ; certifi MPL-2.0 | fait |
| `spark-py:3.5.9` | `spark` | `apache/spark:3.5.9-java17-python3` | 10001:10001 | 1.77 GB | OK, 20/20 (verrou pip, tini et curl vérifiés au build) : `spark-submit --master local[2]`, table Iceberg 1.11.0 écrite et relue, `S3AFileSystem` chargée, `toPandas()` | OpenJDK GPL-2.0-CE ; jars de la distribution Spark (EPL, CDDL) non réaudités | fait |
| `lowcode:3.21` | `lowcode` | `alpine:3.21` (3.21.8) | 10001:10001 | 16.7 MB | OK, 16/16 (re-testée) : init §3.4 contre un faux graal-api (`GET runs/self/code`, unzip, mauvais jeton → 22, archive piégée confinée à `/workspace`) | bash GPL-3.0 ; busybox GPL-2.0-only | fait |
| `unit-guard:1.39.1` | `unit-guard` | `debian:trixie-slim` + binaire de `envoyproxy/envoy:v1.39.1` | 10001:10001 | 201 MB | OK, 22/22 (re-testée) : sans JWT 401, JWT valide 200 (identité = `sub`), en-tête forgé écrasé, mauvaise audience 403, expiré ou autre clé 401, admin injoignable | ca-certificates MPL-2.0 | fait |
| `jupyter:2026-09-21` | `jupyter` | `quay.io/jupyter/scipy-notebook:2026-09-21` | 10001:100 | 5.86 GB | OK, 4/4 étapes : uid 10001 gid 100, tini PID 1, racine RO, noyau (2x+1 = 21, duckdb, MLflow), serveur §4.2 sur 127.0.0.1:8888, HTTP 200 | — | fait |
| `code-server:4.141.0` | `code-server` | `codercom/code-server:4.141.0` (Debian 13, depuis le 2026-10-15) | 10001:10001 | 1.08 GB | OK, 3/3 étapes : uid 10001:10001, tini PID 1, sans sudo ni setuid `fixuid`, racine RO, 127.0.0.1:8080, `/healthz` et éditeur HTTP 200 (commande §4.2 et args legacy) | — | fait |
| `jvm:21` | `jvm` | `eclipse-temurin:21.0.12.1_1-jre-noble` | 10001:10001 | 290 MB | OK, 9/9 étapes (re-testée) : calcul parallèle, tas à 70 % sous `--memory=512m`, ActorSystem Apache Pekko 1.7.0, SIGTERM → crochet d'arrêt et 143 | OpenJDK GPL-2.0-CE | fait |
| `flink:1.20.5` | `flink` | `flink:1.20.5-scala_2.12-java17` | 10001:10001 (installation à 9999, lecture seule) | 996 MB | OK, 6/6 étapes (re-testée) : WordCount `-t local` en rootfs figé ; jobmanager + taskmanager, table Iceberg écrite et relue en SQL ; greffon S3 chargé | OpenJDK GPL-2.0-CE | fait |
| `flink-beam:1.20.5-beam2.76.0` | `flink-beam` | `python:3.11-slim-bookworm` + `/opt/flink`, JRE 17, `boot` de `apache/beam_python3.11_sdk:2.76.0` | 10001:10001 | 1.5 GB | OK, 4/4 étapes : DirectRunner dans l'image ; jobmanager `flink` + taskmanager `flink-beam` + pilote `beam-python`, harnais PROCESS par `boot` sous 10001, wordcount (be 3, to 3), job FINISHED | certifi MPL-2.0 ; OpenJDK GPL-2.0-CE | fait |
| `hadoop:3.4.3` | `hadoop` | `eclipse-temurin:11.0.32.1_1-jre-noble` | 10001:10001 | 1.52 GB | OK, 5/5 étapes : `hadoop version`, sqoop absent, `hadoop fs` en rootfs figé, wordcount MapReduce local, S3A chargé (échec attendu dans le SDK AWS v2, réseau coupé) | jersey CDDL/GPL-2.0-CPE, jetty EPL (livrés par Hadoop) ; OpenJDK | fait |
| `sas:1.0.0` | `sas` | `python:3.11-slim-bookworm` (digest épinglé) | 10001:10001 | 685 MB | OK (`smoke.sh`, 10 contrôles dont les codes 2 et 3) ; corpus de 115 programmes à sorties attendues rejoué AU BUILD (une divergence fait échouer le build) | pandas, DuckDB, sqlglot, pyarrow : BSD/MIT/Apache ; psycopg2 LGPL (lié dynamiquement) | fait (L12, 2026-10-10) |
| `yarn-bridge:1.0.0` | `yarn-bridge` | `eclipse-temurin:11` JRE (étape de récupération de Hadoop recopiée de `hadoop/`) | 10001:10001 | 1.52 GB | OK (`smoke.sh`) : uid, tini, Hadoop 3.4.3, clé trop courte → code 2, écoute 8032/10020 en rootfs figé, client stock sans jeton refusé, sans clé chaque appel refusé | celles de `hadoop:3.4.3` | fait (L12, 2026-10-11) |
| `liquibase:4.33.0` | `liquibase` | `eclipse-temurin:21.0.12.1_1-jre-noble` | 10001:10001 | 299 MB | OK, 5/5 étapes (+ `git` et `jq` depuis le 2026-10-06 : le script `database-migration.run.sh` clone le dépôt et lit le jeton ; l'image publiée au SHA 9ff29ca0 ne les a pas) : `--version` réseau coupé, `update` sur H2 mémoire (Run: 2) par `--defaults-file` et pilote H2 hors image, H2 fichier + `history`, pilotes PostgreSQL et MariaDB chargés | **mariadb-java-client LGPL-2.1** ; jaxb-api CDDL-1.1/GPL-2.0-CPE | fait |
| `beam-java:2.76.0` | `beam-java` | `eclipse-temurin:17.0.20.1_1-jre-noble` | 10001:10001 | 467 MB | OK, 5/5 étapes : identité, tini, curl, JRE 17 ; pipeline compilé hors image puis DirectRunner, et FlinkRunner sur mini-cluster Flink 1.20 local ; `lib.sha256` (247 jars) exact au build | junit 4.13.2 EPL-1.0 ; javax.annotation-api CDDL-1.1/GPL-2.0-CPE | fait |
| `beam-python:2.76.0` | `beam-python` | `python:3.11-slim-bookworm` + JRE 17 | 10001:10001 | 1.2 GB | OK, 4/4 étapes : identité, tini, curl, versions ; DirectRunner multi_processing ; FlinkRunner avec le serveur de jobs préchargé, Flink embarqué, réseau coupé | certifi MPL-2.0 ; OpenJDK GPL-2.0-CE | fait |
| `polars-duckdb:1.0.0` | `polars-duckdb` (low-code `polars` et `duckdb`) | `python:3.11-slim-bookworm` (digest de `python`) | 10001:10001 | 428 MB (couche des paquets : 293 MB) | OK, 12/12 (2026-10-27) : identité, tini PID 1 et code relayé, curl, polars 1.44.2 + duckdb 1.5.6 + httpfs CHARGÉE hors réseau ; un DAG exporté par le moteur (CSV → filtre → agrégation → CSV et Parquet) lancé comme un run (`pip3 install --no-index`, `python3 src/code.py`) en Polars ET en DuckDB, sur CSV local (`--network none`) puis sur MinIO (lecture, écriture CSV et Parquet relu), aucune clé dans l'archive | — | fait (local) ; publication CI à faire |
| `jvm-builder:17` | `jvm-builder` | `maven:3.9.16-eclipse-temurin-17-noble` | 10001:10001 | 1.67 GB | OK, 5/5 étapes : compile `lowcode-flink` et le pipeline Beam HORS LIGNE en rootfs figé, DirectRunner, puis le jar lowcode tourne sur `flink:1.20.5` (be 2, to 2) | dépôt hors ligne mixte (EPL, CDDL, LGPL), qui ne sert qu'au build | fait |
| `knime:5.8.4` | `knime` | `ubuntu:24.04` | 10001:10001 | 1.4 GB | OK, 4/4 étapes : identité, tini, curl, `knime.ini` ; sans workflow : code 2 « No workflow file or directory given » ; workflow d'exemple « CountIf and SumIf » exécuté en batch, code 0, racine RO, réseau coupé | **GPLv3 (+ permissions § 7) et EPL** ; version **FIGÉE** (5.8, dernière avec le batch) | fait |
| `dask:2026.8.0` | `dask` | `python:3.12-slim-trixie` | 10001:10001 | 572 MB | OK, 7/7 (re-testée) : LocalCluster à 2 processus, scheduler + 2 workers, `Client()` lit `DASK_SCHEDULER_ADDRESS`, tableau de bord 200 | — | fait |
| `ray:2.58.0` | `ray` | `python:3.12-slim-trixie` | 10001:10001 | 475 MB | OK, 7/7 (re-testée) : 100 tâches et un acteur ; `ray start --head`, `/api/version` 200, `ray job submit` | certifi MPL-2.0 | fait |
| `python-ml:2026-09-28` | `python-ml` (`tensorflow`, `pytorch`, `xgboost`) | `python:3.12-slim-trixie` | 10001:10001 | 3.24 GB | OK, 7/7 (re-testée) : un entraînement par framework (TF 2.21, torch 2.13 cpu, xgboost 3.3, LightGBM, sklearn), MLflow ; `torchrun` gloo à 2 nœuds, tracker Rabit à 2 workers, rootfs figé | certifi MPL-2.0 | fait |
| `pytorch-gpu:2026-09-28` | variante GPU de `pytorch`, `xgboost` | `nvidia/cuda:12.9.1-base-ubuntu24.04` | 10001:10001 | 8.97 GB | OK, 7/7 sans GPU : torch 2.13.0+cu129 (sm_75…sm_120), triton 3.7.1 chargé, xgboost CUDA, torchrun gloo 2 nœuds, tracker Rabit, rootfs figé ; TensorFlow ABSENT (vérifié). Passe GPU réelle OK : sm_120, régression et convolution cuDNN, `torch.compile` (triton), xgboost `device=cuda` | **NVIDIA propriétaire** (CUDA EULA, cuDNN SLA, Deep Learning Container License) ; licence acceptée par Vincent le 2026-10-23, publiée dans le projet Harbor PRIVÉ `graal-runtime-gpu` uniquement (pas de redistribution publique) | fait |
| `tensorflow-gpu:2026-09-28` | variante GPU de `tensorflow` | `nvidia/cuda:12.9.1-base-ubuntu24.04` | 10001:10001 | 7.67 GB | OK, 7/7 sans GPU : TensorFlow 2.21.0 CUDA 12.5.1 / cuDNN 9, xgboost CUDA, tracker Rabit, rootfs figé ; torch et triton ABSENTS (vérifié). Passe GPU réelle OK : 2 GPU vus, régression et Conv2D sur GPU (sm_120 par JIT du PTX, 16,6 s), xgboost `device=cuda` | **NVIDIA propriétaire** (idem) ; projet PRIVÉ `graal-runtime-gpu` (idem) | fait |
| `mxnet:1.9.1` | `mxnet` | `python:3.8-slim-bookworm` | 10001:10001 | 409 MB | OK, 7/7 (re-testée) : entraînement gluon ; ps-lite `dist_sync` scheduler + server + worker | libgfortran, libgomp, libquadmath GPL-3 + GCC RLE ; certifi MPL-2.0 | fait, **FIGÉE** |
| `dbt:1.11.15` | `dbt` | `python:3.12-slim-trixie` | 10001:10001 | 280 MB | OK, 7/7 (re-testée) en `--network none` : `dbt parse`/`ls` en target trino (jwt) et postgres | **psycopg2-binary LGPL-3.0** ; text-unidecode Artistic/GPL-2+ ; MPL-2.0 (certifi, pathspec, orjson) | fait |
| `airflow:3.3.2` | `airflow` | `python:3.12-slim-trixie` | 10001:10001 | 610 MB | OK, 7/7 (re-testée) : `airflow db migrate` (SQLite dans `/tmp`) puis `airflow dags test` d'un DAG exemple | text-unidecode Artistic/GPL-2+ ; MPL-2.0 | fait |
| `hadoop-assess:0.1.0` | `hadoop-assess` (ADR 0105, lot H6) | `python:3.12-slim-trixie` | 10001:10001 | 199 MB | OK, 4/4 le 2026-10-29 : identité, tini, curl 8.14.1 avec SPNEGO, évaluation complète d'un faux cluster (RM, JobHistory, Oozie, WebHDFS, Ranger) DANS le conteneur en `--read-only`, configuration absente → code 2 ; pytest 17/0 hors image | aucune dépendance pip (bibliothèque standard) ; curl MIT | fait (construite localement ; publication par la CI au merge) |
| `dlt:1.29.1` | `dlt` (ADR 0110) | `python:3.12-slim-trixie` | 10001:10001 | 623 MB | OK, 7/7 le 2026-11-05 : identité, tini, curl et git, code relayé, `git clone` en `--read-only`, pipeline dlt réel vers DuckDB (100 lignes, trace lue) sans réseau, imports psycopg/httpx/cryptography/openpyxl, SIGTERM |
| `corpus:1.0.0` | `dlt` (pipeline `pipelines/corpus`, gros corpus documentaire) | `python:3.12-slim-trixie` | 10001:10001 | non mesurée | **NON CONSTRUITE NI TESTÉE** (aucun démon Docker là où elle a été écrite). **Établi HORS image le 2026-12-12**, dans un venv Python 3.12.3 jetable (glibc 2.39, x86_64) : le verrou `requirements.lock` (81 paquets) s'installe avec la commande du Dockerfile (`pip install --no-deps --require-hashes --only-binary=:all:`), sans roue refusée pour la plateforme (la plus exigeante demande `manylinux_2_34`, aucune ne demande 2_40 : le verrou est compilé pour `manylinux_2_40` mais la glibc de la machine est 2.39, et tout s'est installé), puis `pip check` : « No broken requirements found » ; `smoke-local.sh` (imports, conversion HTML réelle, pipeline dlt de 50 lignes en Parquet local) passe, avec le code Python de `smoke.sh` (fichiers `smoke_*.py` partagés) ; le paquet `pipelines/corpus` installé dans ce venv (`--no-deps`, pytest et jsonschema ajoutés à part, hors verrou, sans changer une version du verrou) passe sa suite sur les versions du verrou : 194 passés, 1 sauté (`test_live`, sans service réel) ; les licences déclarées des 81 paquets sont relevées (« Licences à connaître »). **Reste à la CI, jamais fait** : la construction ; `smoke.sh` DANS l'image (utilisateur 10001, tini en PID 1, curl et git, rootfs en lecture seule, réseau coupé, capacités retirées) ; Tesseract `fra` et `eng` (absent de la machine du relevé, non installé, donc non contrôlé) ; les paquets Debian épinglés. Son Trigger de CI est déclaré dans le dépôt de déploiement (`graal-runtime-corpus-trigger`) et ne s'est jamais déclenché ; le test de l'image n'a donc jamais eu lieu | MarkItDown 0.1.10 (MIT) ; tesseract-ocr 5.5.0 et ses données fra et eng (Apache-2.0) ; pypdfium2 (Apache-2.0/BSD-3) ; licences des 81 paquets du verrou : relevé du 2026-12-12 (« Licences à connaître ») |
| `kafka:4.3.1` | `kafka` | `apache/kafka:4.3.1` (Alpine 3.23, JRE 21) | 10001:10001 | 443 MB | OK, 3/3 étapes (re-testée) : nœud KRaft combiné, topic créé, message produit et consommé, rootfs figé | OpenJDK GPL-2.0-CE | fait |
| `pulsar:4.0.14` | `pulsar` | `apachepulsar/pulsar:4.0.14` (LTS 4.0, depuis le 2026-10-15) | 10001:10001 | 465 MB | OK, 4/4 étapes (re-testée) : standalone, message aller-retour ; `functions localrun` dans un 2ᵉ conteneur (`msg` → `msg!`) | OpenJDK GPL-2.0-CE | fait |
| `mlserver:1.7.1` | `mlserver` | `python:3.12-slim-trixie` | 10001:10001 | 1.48 GB | OK, 5/5 étapes (uvloop 0.21.0, verrou à empreintes) : racine RO, écoute 127.0.0.1 seulement (8080, 8081, 8082), inférence V2 x=10 → 21.0 | — (runtimes `mlserver-alibi-*` en BSL exclus ; `nvidia-nccl-cu13` : BSD-3, vérifié) | fait |
| `tfserving:2.20.0` | `tfserving` | `tensorflow/serving:2.20.0` (Ubuntu 22.04) | 10001:10001 | 821 MB | OK, 5/5 étapes : racine RO, prédiction REST [2.5, 3.0, 4.5] ; REST sur 0.0.0.0:8080 (aucune option d'adresse), gRPC en socket UNIX, `--port=0` accepté | — | fait |
| `torchserve:0.12.0` | `torchserve` | `python:3.12-slim-trixie` + JRE 21 Temurin (archive épinglée par sha256, `/opt/java/zulu21`) | 10001:10001 | 1.25 GB | OK, 5/5 étapes (rejoué le 2026-11-11, JRE Zulu 21.0.13.0.3) : `/ping` Healthy, x=10 → 21.0, les cinq ports sur 127.0.0.1 | OpenJDK GPL-2.0-CE (Zulu CA) ; projet **archivé** | fait |
| `rstudio:4.6.1` | `rstudio` | `rocker/rstudio:4.6.1` (Ubuntu 24.04) | 10001:10001 | 3.37 GB | OK : Rscript 42, `rserver` NON-ROOT sur 127.0.0.1:8787 par défaut, **jamais sans authentification** (2026-10-02, ADR 0028 : démarrage refusé sans `GRAAL_TOOL_CREDENTIAL`, connexion exigée, mauvais mot de passe refusé, `graal-auth-helper`), `client_init` réel, rsession sous l'uid 10001 — non-root **prouvé** | **AGPL-3.0** (RStudio Server) ; R GPL-2\|3 ; pandoc GPL-2 | fait |
| `superset:6.1.0` | `superset` | `apache/superset:6.1.0` (Debian 12) | 10001:10001 | 870 MB | OK, 4/4 étapes : gunicorn sur 127.0.0.1:8088, `/health` 200, 401 sans en-tête, `X-Graal-User: alice` → session alice (AUTH_REMOTE_USER) | — | fait |
| `metabase:0.63.18.2` | `metabase` | `metabase/metabase:v0.63.18.2` (Alpine 3.24, JRE 25) | 10001:10001 | 1.03 GB | OK, 4/4 étapes : 127.0.0.1:3000, `/api/health` ok, compte local amorcé par `/api/setup` | **AGPL-3.0** | fait |
| `grafana:13.2.2` | `grafana` | `grafana/grafana:13.2.2` (Alpine 3.24) | 10001:10001 | 1.4 GB | OK, 4/4 étapes : 127.0.0.1:3000, `/api/health` 200, JWT natif (1 accepté ; sans jeton, autre audience, expiré : 401) | **AGPL-3.0** | fait |
| `zeppelin:0.12.1` | `zeppelin` | `eclipse-temurin:11-jre-noble` + archive netinst (sha512) | 10001:10001 | 542 MB | OK, 4/4 étapes : 127.0.0.1:8080, `%sh` et `%python` = 42 en local ; interpréteurs vivants, 5 sockets en écoute, TOUTES sur la boucle locale (avant correctif : 3 sur `[::]`, 1 sur l'IP du conteneur) | — | fait |
| `mlflow:3.16.1` | — (**service de la plateforme**, pas une charge de `graal-run` : composant `mlflow` de `deploy/graal`, joint par graal-api seul) | `python:3.12-slim-trixie` | 10001:10001 | 948 MB | OK le 2026-09-30 : uid 10001, tini PID 1, racine RO ; magasin PostgreSQL 16 réel par `PGPASSWORD` (absent des 15 lignes de commande), base vide initialisée, expérience + run + paramètre + métrique + artefact servi (`mlflow-artifacts:/`) relus ; redémarrage : `mlflow db upgrade` joué, expérience relue | **psycopg / psycopg-binary LGPL-3.0** (libpq embarquée) | fait |

### Digests `FROM` (relevés le 2026-09-28)

| Digest | Tag | Utilisé par |
|---|---|---|
| `alpine@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507` | `3.21` | toolbox, lowcode, kdc |
| `python@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b` | `3.11-slim-bookworm` | python, beam-python, flink-beam |
| `python@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f` | `3.12-slim-trixie` | dask, ray, python-ml, dbt, airflow, mlserver, torchserve, mlflow, hadoop-assess, dlt, corpus |
| `python@sha256:1d52838af602b4b5a831beb13a0e4d073280665ea7be7f69ce2382f29c5a613f` | `3.8-slim-bookworm` | mxnet |
| `apache/spark@sha256:f3d6eaa8bab8ec2e38f3c3918a5b2f8b253c95bcb19f9e87ad0e0cdacf9df2d5` | `3.5.9-java17-python3` | spark-py (remplace `3.5.9-python3@sha256:af02a459…`, Java 11) |
| `debian@sha256:a99cfc517144bc59b1978475ec53b46ecabec7e43635402ee5b77cc54cd1b20a` | `trixie-slim` | unit-guard |
| `envoyproxy/envoy@sha256:57e14a549d7bd43c8d3f6d03e8cfa653e037d4b38e133acd9b54f38c524401b4` | `v1.39.1` | unit-guard (binaire `envoy` seul) |
| `eclipse-temurin@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443` | `21.0.13.1_2-jre-noble` | jvm, liquibase |
| `eclipse-temurin@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004` | `17.0.21.1_2-jre-noble` | beam-java, beam-python (JRE), flink-beam (JRE) |
| `eclipse-temurin@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61` | `11.0.33.1_1-jre-noble` | hadoop, yarn-bridge, zeppelin |
| `maven@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807` | `3.9.16-eclipse-temurin-17-noble` | jvm-builder ; étape de résolution de liquibase et beam-java |
| `flink@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8` | `1.20.5-scala_2.12-java17` | flink, flink-beam (`/opt/flink`) |
| `apache/beam_python3.11_sdk@sha256:e1964c6453c6412ee6228272fc09414a9d782fb8ccb7c475db06239f40e667e0` | `2.76.0` | flink-beam (binaire `boot` seul) |
| `ubuntu@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3` | `24.04` | knime |
| `nvidia/cuda@sha256:29e5e3425e2e0f5a4e97c9fb4695ba4887cd78210a43cf94c3bcafc6ab01c5e6` | `12.9.1-base-ubuntu24.04` | pytorch-gpu, tensorflow-gpu |
| `apache/kafka@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837` | `4.3.1` | kafka |
| `eclipse-temurin` (JDK/JRE copiés, CVE-2026-114938, 2026-12-06) | `21.0.13.1_2-jre-alpine`, `21.0.13.1_2-jdk-alpine`, `21.0.13.1_2-jre`, `17.0.21.1_2-jdk`, `17.0.21.1_2-jre-noble`, `25.0.5.1_2-jre-alpine`, `25.0.5.1_2-jdk` | kafka, pulsar (`/opt/jvm`), torchserve, spark-py, knime (JRE des greffons), metabase, trino : le JDK de l'amont remplacé, garde de version au build |
| `apachepulsar/pulsar@sha256:d404b4db9b809cd4e8b65fc2120a97dbc024c222fc2d53041d900c7d5a5f1f2d` | `4.0.14` (2026-10-15) | pulsar |
| `tensorflow/serving@sha256:8a208c2322975a1bf04d9c70f2138ef38517bca966d4bd7816ded34e0a9bb257` | `2.20.0` | tfserving |
| `rocker/rstudio@sha256:32446ec3971379748b66639b96e72caed30901f1ebd50b9a38e5ca30d930f6eb` | `4.6.1` | rstudio |
| `apache/superset@sha256:16b50bbef6648912a79e3293d418fefa743ce555d36c5af6b85d859119ed7f88` | `6.1.0` | superset |
| `metabase/metabase@sha256:ca6d63cbedfd0a66a3c0239ac79a9df5f7ef3f2455027ab97e3bb26cbf281999` | `v0.63.18.2` | metabase |
| `grafana/grafana@sha256:ac461fb352abc50da10a51c7d02462e9c05488f11f53f14b3ad79a8145f638a0` | `13.2.2` | grafana |
| `quay.io/jupyter/scipy-notebook@sha256:a8dd44932e91a6fa942c1b9976d0322302bfaf1d8c2f41b0bacc5f775cc94ce6` | `2026-11-02` (Ubuntu 26.04, depuis le 2026-11-07) | jupyter |
| `codercom/code-server@sha256:72ab24b5680ee597dd647b30d82625752f40109b5f61bef90ffbf1ea1f02dbb8` | `4.141.0` (2026-10-15) | code-server |
| `nginxinc/nginx-unprivileged@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6` | `1.29.8-alpine` (depuis le 2026-11-08 ; brotli-libs monté à 1.2.1-r0) | edge-registry (relais d'images de l'edge, ADR 0099 ; remplace la copie octet pour octet de l'amont) |

Tous sur Docker Hub sauf jupyter (quay.io) : en CI, Kaniko les tire par les proxies
Harbor (`--registry-map`, tâche `kaniko-build` du catalogue).

## Licences à connaître

Rien en **BSL** ni en **FSL** dans ce dossier ; tout ce qui les aurait apportés a été
écarté (tableau « Écartés à cause de leur licence »). Le projet Harbor `graal-runtime`
est **public** : y pousser, c'est distribuer. Livrer graal sur le cluster d'un client
l'est aussi.

**AGPL-3.0 — images distribuées à part, logiciel NON modifié (non bloquant)**

| Image | Composant | Ce qu'on a changé | Obligation |
|---|---|---|---|
| `grafana` | Grafana OSS 13.2.2 | uid, tini, chemins de données, télémétrie coupée (variables) | fournir la source correspondante : le tag amont `v13.2.2` suffit, rien n'est modifié |
| `metabase` | Metabase OSS 0.63.18.2 | uid, tini, commande `java -jar` directe, variables | idem, tag `v0.63.18.2` |
| `rstudio` | RStudio Server (édition libre) 2026.09.0+174 | uid, tini, démarrage non-root (options de `rserver`), deux fichiers de configuration | idem ; R (GPL-2\|3) et pandoc (GPL-2) sont aussi dans le socle |

L'AGPL ne « contamine » ni graal ni le code des utilisateurs : ce sont des programmes
séparés, joints par HTTP. Elle s'appliquerait pleinement le jour où l'on MODIFIE leur
code (un greffon compilé dedans, un correctif) : il faudrait alors publier ces
modifications aux utilisateurs de l'espace.

**GPL et copyleft fort**

| Image | Composant | Licence | Remarque |
|---|---|---|---|
| `knime` | KNIME Analytics Platform 5.8.4 (et son JRE embarqué 17.0.5) | GPLv3 + permissions additionnelles (§ 7), plate-forme Eclipse en EPL | redistribuée non modifiée ; seul `knime.ini` est ajusté (cinq lignes) |
| `toolbox` | `busybox-static` 1.37.0-r14 | **GPL-2.0-only** | l'init `graal-tools` le COPIE dans les pods des images tierces (§3.5) : sur un cluster client, c'est une distribution, avec offre de source (aports Alpine, paquet `busybox` 1.37.0-r14) |
| `toolbox`, `lowcode` | bash | GPL-3.0 | paquet de l'OS |
| `mxnet` | `libgfortran.so.3` (dans la roue), libgomp, libquadmath | GPL-3 + GCC Runtime Library Exception | exception : aucune obligation sur le code lié |
| toutes les images JVM | OpenJDK (Temurin, Debian, Azul Zulu pour torchserve) | GPL-2.0 + Classpath Exception | usuel |
| toutes | paquets Debian, Ubuntu, Alpine | licences de l'OS | usuel |

**Copyleft faible, doubles licences**

- LGPL : `mariadb-java-client` 3.5.10 (LGPL-2.1, liquibase) ; `psycopg2-binary` 2.9.13
  (LGPL-3.0 avec exceptions, dbt ; la roue embarque libpq et OpenSSL). Bibliothèques
  utilisées telles quelles, remplaçables : non bloquant.
- MPL-2.0 (par fichier) : `certifi`, `ca-certificates`, `pathspec`, `orjson` (en partie).
- CDDL / EPL : `jaxb-api` (liquibase), `javax.annotation-api` et `junit` 4.13.2
  (beam-java), jersey et jetty (hadoop), jars de la distribution Spark (spark-py, non
  réaudités).
- **`corpus`** (relevé du 2026-12-12 des métadonnées déclarées des 81 paquets de `requirements.lock`, installés
  hors image dans un venv jetable ; rejouable par
  `<venv>/bin/python -I runtime-images/corpus/licences.py` (le venv de `smoke-local.sh`) ; ce sont des déclarations, pas un avis
  juridique) : **78 permissives** (MIT, BSD, Apache-2.0, PSF, MIT-CMU, Zlib, 0BSD, CC0), **2 copyleft faible**,
  **1 déclaration ambiguë**, **aucune copyleft forte déclarée**.
  - `certifi` 2026.11.20 : MPL-2.0 (le fichier `LICENSE` porte l'avis MPL 2.0 du bundle de certificats dérivé de Mozilla, sans le texte complet).
  - `orjson` 3.13.0 : `MPL-2.0 AND (Apache-2.0 OR MIT)` ; les trois textes sont dans le `.dist-info`.
  - `python-dateutil` 2.9.0.post0 : métadonnée « Dual License » ; classifieurs BSD et Apache ; le fichier `LICENSE`
    est le texte Apache-2.0 (la mention BSD y figure aussi). Famille permissive en pratique, non classée par l'outil.
  - Textes de licence embarqués qui citent du GPL/LGPL sans que la licence déclarée du paquet le soit : `numpy`
    (`libgfortran` de `libscipy_openblas`, GPL-3.0-or-later avec GCC Runtime Library Exception), `lxml`
    (iconv LGPL-2.1, cité parmi les bibliothèques liées), `pillow` (xz/liblzma : extraits GPL/LGPL du build,
    « aucun de ces fichiers ne se retrouve dans les binaires »), `gitdb` (jeux de test de `git`, GPL, non utilisés),
    `pypdfium2` (dépendances de PDFium listées dans `BUILD_LICENSES`). Même situation que `mxnet` ci-dessus :
    exception de runtime ou fichiers de test.
  - Les paquets Debian (dont `tesseract-ocr`, Apache-2.0) ne sont pas dans ce relevé.
- `text-unidecode` 1.3 (dbt, airflow) : Artistic License **ou** GPL-2+, au choix.
- PSF-2.0 (permissive) : Python, `typing_extensions`, `aiohappyeyeballs`.
- La « BSL-1.0 » relevée dans torch est la **Boost** Software License (permissive), pas
  la Business Source License.

**Propriétaire — acceptée le 2026-10-23, publiée en PRIVÉ seulement**

> 2026-11-15 : décision de Vincent, ces deux recettes quittent l'arbre PUBLIC (exclues par `dev/publication/publication.toml`) et iront dans le futur dépôt privé `graalsystems/graal-distribution`, après revue de licence : `rapports/nvidia-licences.md`. Reste dans le public : `mlserver` (roue `xgboost` complète, voir plus bas).

`pytorch-gpu` et `tensorflow-gpu` (qui remplacent `python-ml-gpu` depuis le 2026-09-28) :
socle `nvidia/cuda` (NVIDIA Deep Learning Container License) et roues `nvidia-*-cu12`
(cuBLAS, cuDNN, cuFFT, cuSOLVER, cuSPARSE, NCCL, nvJitLink, nvcc/ptxas pour tensorflow-gpu,
nvshmem et cuSPARSELt pour pytorch-gpu… sous CUDA EULA et cuDNN SLA).
**Vincent a accepté ces licences le 2026-10-23** (CUDA EULA, cuDNN SLA, NVIDIA Deep Learning
Container License). Cette acceptation vaut USAGE ; elle n'est **pas** une validation de
REDISTRIBUTION publique (en particulier de nvcc/ptxas et nvshmem), et c'est le sujet distinct
F12.1 du registre des écarts (publication open source du dépôt). Les deux images ont donc leur
Trigger mais sont publiées dans le projet Harbor
**PRIVÉ** `graal-runtime-gpu` (`registry.example.com/graal-runtime-gpu/<image>:<sha>`),
**jamais** dans le projet public `graal-runtime` (projet privé, quota 60 Gio, rétention
3 derniers pushs par dépôt). Conséquence : `graal-run` n'a pas de secret de pull, donc un pod GPU ne
tire pas ces images anonymement ; le credential doit être fourni par run par graal-api (secret
`<clé>-pull`, ADR 0083). `python-ml`
utilise `xgboost-cpu` justement parce que la roue `xgboost` tire `nvidia-nccl`.

**À relire (le seul composant NVIDIA encore dans le projet PUBLIC, voir `rapports/nvidia-licences.md`) : `mlserver` garde la roue `xgboost` COMPLÈTE**, exigée par
`mlserver-xgboost` (`xgboost[scikit-learn]` ; `xgboost-cpu` ne satisferait pas `pip check`).
Son `libxgboost.so` (86 Mo, contre ~5 Mo pour la variante CPU) embarque du code CUDA
compilé, et la roue ne livre que la licence Apache-2.0 de XGBoost : les conditions NVIDIA
de redistribution de ce code (runtime CUDA lié statiquement, a priori « redistribuable »
selon la CUDA EULA) n'ont pas été relues. `nvidia-nccl-cu13`, tiré avec elle, est BSD-3.

**Écartés à cause de leur licence**

| Écarté | Licence | Remplacé par |
|---|---|---|
| Akka | BSL | Apache Pekko (Apache-2.0), dans le jar de l'utilisateur ; l'image `jvm` n'embarque rien |
| Liquibase ≥ 5.0 | FSL-1.1-ALv2 — alors que le POM Maven de `liquibase-core` 5.x affiche encore « Apache 2.0 » (faux : `LICENSE.txt` des tags v5.0.0 et v5.0.4 vérifiés) | Liquibase 4.33.0, dernière 4.x, Apache-2.0 |
| Archive officielle Liquibase | contient `liquibase-commercial` (propriétaire) et des pilotes non libres | jars résolus depuis Maven Central, liste exacte `lib.sha256` |
| `mlserver-alibi-*` | BSL 1.1 | non installés |
| roue `xgboost` (python-ml) | tire `nvidia-nccl` (NVIDIA) — relu le 2026-09-28 : la roue `nvidia-nccl-cu13` est sous **BSD-3** (NVTX : Apache-2.0) ; restent la taille (5 Mo contre 86 Mo de `libxgboost.so` + 305 Mo de NCCL) et le code CUDA compilé dans la roue complète | `xgboost-cpu`, même module |

**Versions figées, projets arrêtés**

- ⚠ **`mxnet:1.9.1` est une image FIGÉE d'un projet retiré** : Apache MXNet est à
  l'Apache Attic depuis 2023 (1.9.1 est la dernière version) et tourne sur Python 3.8,
  en fin de vie depuis octobre 2024. Plus aucun correctif, y compris de sécurité.
  Réservée aux jobs mxnet hérités ; aucun nouveau job ne doit la viser (D-O5).
- ⚠ **`torchserve:0.12.0`** : dépôt `pytorch/serve` ARCHIVÉ depuis août 2025 ; 0.12.0
  (septembre 2024) est la dernière version, plus aucun correctif. Image reconstruite sur
  Debian 13 et torch 2.14 (l'officielle : Ubuntu 20.04, Python 3.9, torch < 2.6 exposé à
  CVE-2025-32434). Pour un socle durable du serving PyTorch : runtime personnalisé
  MLServer (Apache-2.0) ou NVIDIA Triton (BSD-3).
- **Sqoop 1.4.7 retiré** (Attic depuis 2021, incompatible avec Hadoop 3.4 : voir `hadoop`).
- **MLServer 1.7.1** : dernière version publiée en juin 2025.
- **dbt-core 1.11.15** et non 1.12 : depuis 1.12, un sdist dont le backend de build
  télécharge un binaire Rust de 174 Mo pendant le `pip install`, incompatible avec
  `--only-binary` et sans vérification de ses dépendances de build. Passer à 1.12 est une
  décision.
- **torch 2.13.0 / xgboost 3.3.0** (et non 2.14.0 / 3.4.1) dans python-ml, pytorch-gpu et
  tensorflow-gpu : une seule pile CUDA 12.9, imposée par TensorFlow 2.21 (CUDA 12) et la
  cible Blackwell sm_120 (CUDA ≥ 12.8) ; gardée après la scission pour que CPU et GPU
  exécutent les mêmes versions.
- ⚠ **`knime:5.8.4` est FIGÉE** : à partir de 5.9, KNIME ne distribue plus l'exécution
  batch (voir la note knime). La série 5.8 ne recevra plus de correctifs, et son JRE
  embarqué est un 17.0.5 de 2022, que l'image n'a pas remplacé.
- Java 11 pour `hadoop` (Hadoop 3.4 ne prend en charge que 8 et 11) et `zeppelin` (0.12
  cible Java 11).

## Notes par image

### toolbox

Image des init-containers du graphe de run (`unseal`, `fetch`, `graal-tools`) et
runtime du type `bash` (§3.2). Remplace `dwdraju/alpine-curl-jq:latest` et
`amazon/aws-cli`. Paquets alpine natifs, aucun binaire téléchargé à la main :
`bash=5.2.37-r0`, `curl=8.14.1-r3`, `jq=1.7.1-r0`, `unzip=6.0-r15`,
`ca-certificates=20261020-r0`, `aws-cli=2.22.10-r0`, `tini-static=0.19.0-r3`
(`/sbin/tini-static`, lien `/usr/bin/tini`), `busybox-static=1.37.0-r14`
(`/bin/busybox.static`). Ces deux binaires STATIQUES sont ceux que `graal-tools`
copie dans les pods dont l'image n'est pas une image graal-runtime (§3.5) : vérifié
dans `debian:trixie-slim`, sans musl.

**`kubectl` est retiré** (§3.2, §3.27 ; 252 → 193 MB) : plus aucun conteneur de run ne
parle à l'API Kubernetes, et aucun gabarit actuel ne lance `kubectl` depuis la toolbox
(les usages restants, reaper et kubeconfig, sont sur `bitnami/kubectl`).
`/workspace` est créé en 10001. Smoke : `runtime-images/toolbox/smoke.sh`.

### image-builder

L'outil de CONSTRUCTION d'image de runtime par le locataire ([ADR 0097](../docs/adr/0097-construction-d-images-de-runtime-par-le-locataire-sans-root.md),
2026-10-27) : le conteneur de poussée du Job `runtime-build.yaml.ftl`. = la toolbox publiée (SHA 8e9a0703, par
digest) + le binaire statique `crane` 0.22.1, COPIÉ de son image officielle épinglée par digest
(`gcr.io/go-containerregistry/crane`, par le proxy Harbor `gcr-proxy`) : aucun téléchargement à la main, aucun
`RUN` réseau, l'image se construit hors ligne. Ni démon, ni root : `crane append` ajoute UNE couche à une base et
pousse, en HTTP. Clé : `graal.runtime.images.image-builder` (`GRAAL_RUNTIME_IMAGE_IMAGE_BUILDER`, vide = 501).
Smoke : `runtime-images/image-builder/smoke.sh` — uid 10001, tini en PID 1, rootfs en lecture seule, `--network
none`, puis le geste entier contre un registre jetable (`crane registry serve`) : base fabriquée, couche du site
utilisateur ajoutée, labels, digest relu, 2 couches. Licence : crane Apache-2.0.

### python

Remplace `graalsystems/python:3.9-release-2`. `pandas==3.0.6`, `pyarrow==25.0.1`,
`s3fs==2026.9.0`, `boto3==1.43.75` — **pas la toute dernière boto3** : `s3fs` embarque
`aiobotocore`, qui plafonne `botocore<1.43.76` (voir `python/requirements.in`). Ajouts du
2026-09-28 (§3.1, ADR 0020) : `pyiceberg[pyarrow,s3fs,sql-sqlite]==0.12.0`,
`sqlalchemy==2.1.1`, `mlflow-skinny==3.16.1` (3.18.0 depuis le 2026-11-07, CVE-2026-116692 ; le client seul, même version que le mlflow
de jupyter), `pip==26.2.1` (il n'était pas épinglé), tini et curl en paquets apt épinglés.
498 → 688 MB, surtout les dépendances de mlflow-skinny. **Verrou à empreintes depuis le
2026-09-28 (second passage)** : `requirements.in` → `requirements.lock` (76 paquets, pip
compris), installé en `--no-deps --require-hashes --only-binary=:all:` puis `pip check`,
comme la famille Python. Prouvé hors Docker : les 76 roues cp311 manylinux ≤ 2.36
téléchargées avec ces options (empreintes vérifiées, aucune sdist), installées hors ligne
dans un venv Python 3.11, `pip check` propre, table Iceberg écrite et relue et run MLflow du
smoke rejoués. Reconstruite après la remise en service de Docker (2026-09-28) : SMOKE OK 16/16.

Ajouts du 2026-10-28 (cas d'usage « extraction retail à la demande », dépôt
`graalsystems/example-retail-extraction`) : `duckdb==1.5.6` (même version que
`polars-duckdb`), `xlsxwriter==3.3.0` (xlsx en flux, ZIP64), `pyiceberg-core==0.10.1` (sans lui,
pyiceberg refuse d'écrire une table partitionnée par mois). Verrou régénéré sans autre montée de
version (trois paquets ajoutés). Bloc ajouté au smoke : table partitionnée par mois écrite puis
relue, somme `decimal(38,10)` exacte en DuckDB, xlsx en flux. **Prouvé hors Docker seulement**
(bloc Python rejoué dans un venv aux mêmes versions, 2026-10-28) ; build et `smoke.sh` de l'image
à faire par la CI.

pip à l'exécution, sans root, dans les deux modes du pod :
- rootfs inscriptible (run.sh legacy) : `site-packages` et `/usr/local/bin` appartiennent
  à 10001, un `pip3 install` nu marche ;
- `readOnlyRootFilesystem` : le run.sh de l'orchestrateur doit appeler
  `pip3 install --user --no-index --find-links /workspace/files …` (installe dans
  `$HOME/.local`, déjà sur `sys.path` et sur `PATH`). Testé.

`PIP_USER=1` n'est volontairement PAS posé : il casserait tout `pip install` dans un venv.
MLflow 3.16 refuse le magasin fichier local sans `MLFLOW_ALLOW_FILE_STORE=true` (le smoke
le pose pour lui-même ; en production le client parle à la façade MLflow de graal-api).

### spark-py

Remplace `graalsystems/spark:python-3.3.1-release-2`. **Socle changé** :
`apache/spark:3.5.9-java17-python3` (Java 17, Ubuntu 22.04, Python 3.10) au lieu de la
variante Java 11, parce que `iceberg-spark-runtime-3.5_2.12:1.11.0` — la version
d'Iceberg de Trino 483 (`dep.iceberg.version` de `trino-root-483`) — est compilé pour
Java 17 (classes version 61). Repli si Java 17 est refusé : Iceberg 1.10.2, qui tourne
sur Java 11, au prix d'un écart de version mineure avec Trino.

Jars ajoutés, **sha256 vérifié au build** (l'ancien Dockerfile téléchargeait
`hadoop-aws` et le SDK AWS sans aucune vérification) : `hadoop-aws-3.3.4` +
`aws-java-sdk-bundle-1.12.262` (appariés à la version Hadoop du socle, propriété
`aws-java-sdk.version` du POM `hadoop-project-3.3.4`), et Iceberg 1.11.0. Au relevé, sha1
de Maven Central et signature PGP contrôlés pour les trois. `pandas==2.3.3` et
`pyarrow==25.0.1` pour `toPandas()` et les UDF pandas (pandas 3 exige un Python plus
récent que le 3.10 du socle), **par un verrou à empreintes** depuis le second passage du
2026-09-28 : `requirements.in` → `requirements.lock` (7 paquets : numpy 2.2.6, dateutil,
pytz, six, tzdata), `--no-deps --require-hashes --only-binary=:all:` puis `pip check`, sans
`--root-user-action` (le pip du socle est le 22.0.2 d'Ubuntu). Prouvé hors Docker avec ce
même pip 22.0.2 sur Python 3.10 : 7 roues manylinux ≤ 2.35, installation stricte hors ligne,
`pip check` propre, aller-retour pandas ↔ Arrow. Reconstruite après la remise en service : SMOKE OK 20/20.
Troisième passage (même jour) : le build vérifie aussi `tini` 0.19.0-1 et `curl`
7.81.0-1ubuntu1.25 hérités du socle (`dpkg-query`, puis `curl --version`) — contrôles rejoués
hors Docker contre `/var/lib/dpkg/status` du socle au digest du FROM, version faussée refusée.

`ENTRYPOINT = tini -g -- /opt/entrypoint.sh` : l'entrypoint amont est GARDÉ, car le
scheduler legacy soumet encore en `k8s://` avec cette image et ses exécuteurs en
dépendent ; en mode normal il fait `exec "$@"` (la commande reste l'enfant direct de
tini, vérifié). `iceberg-aws-bundle` (SDK AWS v2) n'est PAS embarqué : avec HadoopFileIO
et S3A l'image suffit ; si la façade REST Iceberg (L-I1) impose `S3FileIO`, il faudra
l'ajouter. Renuméroté de 185 à 10001 (`/opt/spark/work-dir` et `/opt/spark/conf` à
10001). Smoke : `runtime-images/spark-py/smoke.sh`.

**Mise à jour du 2026-11-01** (relue sur le Dockerfile actuel) : le paragraphe « Jars ajoutés » ci-dessus décrit le
premier passage. Le Dockerfile pose aujourd'hui Hadoop 3.4.2 (`hadoop-client-api`, `hadoop-client-runtime`,
`hadoop-aws`, `hadoop-yarn-server-web-proxy`) avec le SDK AWS v2 `bundle-2.55.10`, Iceberg 1.11.0, les pilotes JDBC
(postgresql, mariadb, mssql, ojdbc11), netty 4.1.137 et ZooKeeper 3.9.6 — chacun à sha256 figé. **ADR 0105, lot H9** :
`openlineage-spark_2.12-1.54.0` (Apache-2.0, publiée le 2026-10-12, sha1 identique au `.sha1` de Maven Central,
sha256 figé), l'auditeur posé par le gabarit `lineage.spark.sh.ftl` en transport `file` (jamais par
`spark-defaults.conf`, que `--properties-file` rend inopérant). Smoke §3 : un `spark-submit` avec l'auditeur écrit au
moins un événement `COMPLETE` portant des sorties. **Reconstruite localement le 2026-11-04** : Maven Central rendait
429 au `curl` du build depuis ce poste, les 31 jars ont donc été tirés par Maven puis copiés à la place des `curl`, les
`sha256sum -c` du Dockerfile inchangés (artefacts identiques) ; pip par le proxy du poste (`--require-hashes`
inchangé). `smoke.sh` : **tout PASS**, dont « OpenLineage : 9 événement(s) COMPLETE écrits » et « 5 COMPLETE avec des
sorties (écriture Iceberg) ». La CI la reconstruit au merge, avec ses vrais `curl` (Trivy CRITICAL bloquant : le jar
embarque des dépendances ombrées).

### jupyter

Remplace `docker.io/graalsystems/jupyter`. Le scheduler ne surcharge ni `command`
ni `args` pour ce type de workspace (`workspace.deployment.yaml.ftl`) — il compte
sur l'entrypoint standard `docker-stacks` (`start-notebook.py`). **uid:gid = 10001:100**
(pas 10001:10001 comme les autres) : `jovyan` appartient au groupe partagé
`users` (gid 100, bit setgid sur `$HOME` et `$CONDA_DIR`) qui est le mécanisme
natif `docker-stacks` pour que les fichiers créés restent accessibles — on a gardé
ce groupe et seulement renuméroté l'uid (`usermod -u 10001 jovyan` +
`chown -R 10001:100 /home/jovyan /opt/conda`), plutôt que de le casser. C'est la **seule
exception de gid** du dossier, désormais écrite `USER 10001:100` (le `USER 10001` d'avant
tombait sur le même gid par `/etc/passwd`, sans le dire).
Ajouté : `mlflow==3.16.1` (3.18.0 depuis le 2026-11-07), `trino==0.340.0` (client Trino officiel), `boto3==1.43.101`,
`duckdb==1.5.5`.

**Mise aux conventions (second passage du 2026-09-28).**
- PID 1 : le socle docker-stacks lançait DÉJÀ `tini -g -- start.sh`, mais par un
  ENTRYPOINT hérité, invisible à la lecture du Dockerfile (d'où « pas de tini » à l'audit).
  Il est maintenant écrit : `ENTRYPOINT ["/usr/bin/tini", "-g", "--", "start.sh"]`,
  `CMD ["start-notebook.py"]` (redéclarée : poser ENTRYPOINT efface la CMD héritée).
- tini `0.19.0-1` et curl `8.5.0-2ubuntu10.13` sont des paquets Ubuntu 24.04 du socle,
  figés par son digest ; le build **vérifie** ces deux versions (`dpkg-query`) et échoue
  si le socle change — relevées sans Docker dans `/var/lib/dpkg/status` de l'image.
- pip : l'ancien `pip install` des quatre ajouts était sans empreinte. Désormais
  `requirements.lock` : les **40** paquets absents du socle, à empreintes,
  `--no-deps --require-hashes --only-binary=:all:` puis `pip check`. La résolution est
  contrainte par `base-installed.txt` (les 231 distributions conda du socle, relevées par
  `crane export` au digest du FROM, egg-info compris) : aucun paquet du socle n'est
  remplacé ; les 59 dépendances qu'il fournit déjà sont exclues du verrou. Procédure de
  régénération dans `requirements.in`, rejouée : verrou identique.
- Prouvé hors Docker : les 40 roues cp313 manylinux ≤ 2.39 téléchargées avec les options
  du Dockerfile (empreintes vérifiées) ; `pip check` sur les métadonnées RÉELLES du socle
  (231 dist/egg-info extraits) seules puis avec les 40 ajouts : propre les deux fois ; dans
  un venv 3.13 aux versions du socle + verrou : notebook exécuté par nbconvert (x=10 → 21.0,
  duckdb, MLflow), serveur `jupyter lab` avec la configuration `/etc/jupyter` de l'image et
  les args du §4.2 : `/w/smoke/api` 200, POST de noyau refusé sans XSRF (403) puis accepté
  avec le cookie `_xsrf` de `/lab`, suppression 204, écoute sur 127.0.0.1 seulement.
  Deux défauts du smoke trouvés ainsi et corrigés avant tout build.
- Smoke : `runtime-images/jupyter/smoke.sh` (sans `--user`, racine en lecture seule avec
  tmpfs sur `/tmp`, `/workspace` et `/home/jovyan`). Lancé sur l'image reconstruite après
  la remise en service : SMOKE OK (4/4 étapes).

⚠ Repéré pendant la recherche scheduler (pas corrigé ici, hors périmètre image) :
le `Deployment` workspace déclare `containerPort: 8080` pour tous les types alors
que le sidecar `oauth2-proxy` route vers `127.0.0.1:8888` (port par défaut Jupyter)
pour le type `jupyter` — `8080` semble copié-collé depuis vscode et probablement
mort/faux. À signaler à l'agent backend avant de brancher `oauth2-proxy` dessus.

### code-server

Remplace `docker.io/graalsystems/code-server`. Le scheduler lance
`args: ["/home/coder/projects/", "--auth", "none"]` sur l'entrypoint standard,
`PORT=8080`, et monte un volume sur `/home/coder/projects/`. uid:gid 10001:10001
(déclaré explicitement dans le Dockerfile — `usermod` seul ne change que l'uid, pas
le gid ; une première version de l'image avait un uid/gid incohérents (10001:1000),
corrigé avant le smoke final).

⚠ Le legacy fait `sudo chown -R coder:coder /home/coder/` dans un initContainer au
démarrage — **incompatible avec PSA restricted** (pas de sudo/élévation à
l'exécution). Ici `/home/coder` et `/home/coder/projects` sont déjà à 10001:10001
au build, donc plus besoin de chown-at-start pour ce répertoire précis. Reste un
gap côté scheduler, pas côté image : le volume `workspace-volume` (emptyDir) monté
par-dessus `/home/coder/projects/` à l'exécution aura l'ownership par défaut de
Kubernetes (root, sauf `fsGroup` posé côté pod) — à corriger dans le
securityContext du Deployment, pas ici (voir "Écarts trouvés").

**Mise aux conventions (second passage du 2026-09-28).** L'entrypoint amont
(`/usr/bin/entrypoint.sh` : `fixuid` setuid root, `sudo` pour `DOCKER_USER`, `dumb-init`) n'est
plus utilisé : `ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/usr/bin/code-server"]`, tini en
paquet Debian 13 épinglé (`0.19.0-3+b8`), curl du socle (figé par le digest). `CMD` = la
commande du §4.2 (`--auth none --bind-addr 127.0.0.1:8080 /home/coder/projects`) — curl
`8.14.1-2+deb13u5` du socle vérifié au build (`dpkg-query`, troisième passage) : seul
`guard` joint le serveur. Les args du legacy (`/home/coder/projects/ --auth none`)
remplacent la CMD ; code-server écoute alors sur son adresse par défaut, `127.0.0.1:8080`,
exactement où relaie l'oauth2-proxy legacy (`--upstream=http://127.0.0.1:8080`,
`workspace.deployment.yaml.ftl:225-228`) — l'ancienne image écoutait sur `0.0.0.0`.
Durcissement : la règle `coder ALL=(ALL) NOPASSWD:ALL` est retirée, `fixuid` perd son bit
setuid, le groupe `coder` passe en gid 10001. Perdu : les scripts `ENTRYPOINTD`
(`/entrypoint.d`), inutilisés. Smoke : `runtime-images/code-server/smoke.sh` (sans
`--user`, racine en lecture seule, tmpfs sur `/tmp`, `/workspace`, `/home/coder` et
`/home/coder/projects`). Lancé sur l'image reconstruite après la remise en service :
SMOKE OK (3/3 étapes). Ses attentes avaient d'abord été rejouées sur le binaire officiel 4.138.0 (sha256 de la release GitHub vérifié) :
`/healthz` → 200, `/` → 302 puis 200, args legacy → écoute sur `127.0.0.1:8080`.

Smoke réel (rejoué le 2026-09-24 sur un poste de développement, image 1.07 GB) : conteneur démarré
avec exactement les args du scheduler
(`/home/coder/projects/ --auth none --bind-addr 0.0.0.0:8080`), **sans** `--user`
explicite (donc sur l'identité par défaut de l'image, confirmée `uid=10001(coder)
gid=10001`) et sous `--cap-drop=ALL --security-opt=no-new-privileges` → `curl`
répond HTTP 302, serveur code-server démarre normalement. Une ligne `fixuid: fixuid
is not running as root` apparaît dans les logs — **bénigne** : `fixuid` (mécanisme
setuid upstream codercom pour corriger l'ownership au démarrage) ne peut pas
s'exécuter sous `no-new-privileges` (c'est le but de ce flag), mais notre image n'en
a pas besoin puisque `/home/coder` est déjà à la bonne ownership au build — aucune
erreur de permission dans les logs, le serveur répond correctement.

### lowcode

Image de l'init `lowcode` (§3.4) : `GET $GRAAL_API/api/v1/runs/self/code` avec le jeton
de run, puis décompression dans `/workspace` ; le run continue avec l'image du mode
traduit (python, spark…). bash, curl, jq, unzip, ca-certificates et tini-static, aux
MÊMES versions et sur le MÊME digest que la toolbox. Deux écarts assumés avec « toolbox +
unzip » (§3.27) : pas de `FROM toolbox` (elle n'est dans aucun registre, donc sans digest
à épingler) ; ni aws-cli ni busybox-static (l'init ne parle qu'à graal-api) — 17 MB
contre 193. Le `chmod --recursive` que BusyBox refusait (échec de l'init legacy) n'est
plus nécessaire.

### unit-guard

Sidecar `guard` de toute unité exposée (§4.1). L'image officielle d'Envoy démarre en
root et descend en uid 101 par `su-exec`, interdit sous PSA restricted : le binaire
`envoy` est donc copié depuis l'image officielle épinglée sur une Debian 13 slim
(tini, curl, ca-certificates épinglés), `USER 10001`. **Aucune configuration dans
l'image** : graal-api la rend dans la ConfigMap de l'unité, montée en
`/etc/envoy/envoy.yaml`. Gabarit de référence exercé par le smoke :
[`unit-guard/envoy.example.yaml`](unit-guard/envoy.example.yaml) — `header_mutation` →
`jwt_authn` (en-tête `X-Graal-Assertion` seul, `iss`, `aud`, `exp` obligatoire,
`forward: false`, `claim_to_headers` de `sub`, `remote_jwks` sur `graal-api:8080`, cache
300 s) → routeur vers `127.0.0.1:<port>`, WebSocket compris, sans interface
d'administration. `--concurrency 2` : sans lui, Envoy lance un worker par cœur de
l'HÔTE. Contrôle négatif fait : sans `header_mutation`, `jwt_authn` 1.39 retire déjà les
en-têtes forgés — la mutation est une seconde barrière, gardée.

### jvm

JRE 21 générique : `spring-batch`, `spring-cloud-data-flow` (tâches et flux sans
serveur SCDF, D-O6), `akka-data-pipeline` via **Apache Pekko** (§3.23 à §3.25). Aucune
bibliothèque applicative : Spring et Pekko viennent dans le jar « fat » de
l'utilisateur. `/__cacert_entrypoint.sh` du socle exige root : remplacé par tini.

### flink

Flink 1.20.5 (LTS) depuis l'image officielle, sans son entrypoint (qui réécrit
`conf/config.yaml` à chaque démarrage et descend en `flink` par `gosu`). Greffon
`flink-s3-fs-hadoop` activé AU BUILD ; `iceberg-flink-runtime-1.20` **1.11.0** (même code Iceberg que
Spark et Trino ; 1.12.0 du 2026-10-15 au 2026-10-19) et `iceberg-aws-bundle` **1.12.0** — le SDK AWS
seul, relogé, sans classe d'Iceberg (la 1.11.0 ombre netty 4.2.13, CVE-2026-75595) — complété du client
HTTP `apache-client` 2.54.17 + httpclient 4.5.14, httpcore 4.4.16, commons-codec 1.17.1 (le bundle 1.12.0
ne porte que `apache5`, inconnu d'Iceberg 1.11.0 ; sonde `smoke/S3FileIOSonde.java`), client Hadoop
ombré 3.4.3 et commons-logging (le catalogue Iceberg de Flink exige
`org.apache.hadoop.conf.Configuration`) : sha256 figés. Le smoke compile `smoke/CatalogueGraal.java`
(JDK 17 épinglé, hors image) et le lance deux fois sur un `GRAAL_FLINK_CATALOG_SQL` de la forme que le
run reçoit (catalogue hadoop local) : 2 lignes écrites, comptées par le nom. Un *catalog store* passé
en `-D` à `flink run` n'est PAS lu par le `TableEnvironment` d'un jar (mesuré sur 1.20.5).
`FLINK_LOG_DIR=/tmp/flink-log`. Écart documenté : `/opt/flink` reste à l'uid amont 9999,
en lecture seule pour 10001 (un `chown -R` global doublait l'image, 1,53 → 0,996 GB).
jemalloc n'est plus activé par défaut (l'entrypoint amont le faisait) : `LD_PRELOAD` à
poser par le run.sh si on le veut. curl vient du socle (7.81.0-1ubuntu1.29, relevé par
`crane export` au digest du FROM) ; pas de contrôle de version ajouté au build, pour ne pas
invalider le smoke passé sur ce Dockerfile : le build exécute déjà curl (les cinq jars) et le
smoke lance `curl --version` sous `set -euo pipefail`.

### flink-beam

Taskmanagers des pipelines Beam **Python** sur Flink (§3.22) : `python:3.11-slim-bookworm`
(le Python n'existe pas en 3.11 stable dans l'Ubuntu 22.04 de l'image flink) + `/opt/flink`
copié de l'image officielle au même digest que `flink` + JRE 17 + binaire `boot` de
`apache/beam_python3.11_sdk:2.76.0`. Mêmes ajouts que `flink` (garder les deux listes
identiques). `RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1` (sinon `boot` crée un venv dans
`/opt/apache/beam-venv`, non inscriptible) ; `PIP_USER=1` (les dépendances mises en scène
s'installent dans HOME). **Couplage à préserver** : `beam-python` (pilote) et `flink-beam`
(taskmanagers) doivent garder le même Python 3.11 au même digest et le même
`requirements.lock` (identiques hors en-tête, vérifié) — le pipeline est sérialisé d'un
côté et relu de l'autre. La construction tire `apache/beam_python3.11_sdk` (771 MB
compressés) pour le seul binaire `boot`.

Premier build (2026-09-28, après la remise en service) : deux défauts, corrigés. (1) `boot`
hérite du répertoire courant du taskmanager et y écrit `pipeline_options.json` : sous
`WORKDIR /opt/flink` (racine en lecture seule), le harnais mourait (« read-only file
system ») ; `WORKDIR /tmp`. (2) Côté smoke, et **à reporter dans la fiche §3.22** : sans
`--flink_submit_uber_jar`, le serveur de jobs du pilote range les artefacts du pipeline dans
SON `/tmp`, que le taskmanager (autre pod) ne voit pas (FileNotFoundException
`…pickled_main_session`) ; avec, ils partent dans le jar soumis à l'API REST du jobmanager.
Ensuite : SMOKE OK (4/4 étapes).

### hadoop

Types `hadoop` (commande) et `mapreduce` en mode LOCAL (§3.18, §3.19). JRE 11, Hadoop
3.4.3 (archive vérifiée par sha512 Apache et GPG, puis sha256 figé), S3A : `hadoop-aws`
3.4.3 + SDK AWS v2 `bundle` 2.55.10 (2.35.4 jusqu'au 2026-10-15) + `analyticsaccelerator-s3` 1.3.1, versions lues
dans le POM `hadoop-project-3.4.3` (l'archive ne livre plus ni hadoop-aws ni le SDK
depuis 3.4.2). Build en UNE étape depuis le 2026-10-15 (OOM Kaniko, voir « Remise au vert »), docs et bibliothèques statiques retirées. L'archive
(515 Mo) vient de `dlcdn.apache.org`, `archive.apache.org` en repli : ce dernier plafonnait
à ~100 Ko/s le 2026-09-28 (plus d'une heure) ; même traitement pour zeppelin. Le sha256
figé juge l'archive quelle que soit sa source.

**Sqoop 1.4.7 n'est PAS dans l'image** — incompatible avec Hadoop 3.4, mesuré (JDK 11,
import H2 en local) : Sqoop analyse ses options par réflexion sur commons-cli 1.2
(`Option.addValueForProcessing`, absent du 1.9 livré par Hadoop : « Missing argument for
option: driver ») ; remettre commons-cli 1.2 en tête casse `GenericOptionsParser` de
Hadoop. Recommandation appliquée (`bridge-yarn.md` §6, Q8) : `sqoop` = façade Spark JDBC
sur l'image `spark`. **À trancher** : la fiche §3.20 garde encore les deux options.

### liquibase

Type `database-migration` (§3.15) : JRE 21, Liquibase 4.33.0, pilotes PostgreSQL et
MariaDB. Jars résolus depuis Maven Central, vérifiés contre la liste exacte
`lib.sha256` (12 jars) ; `liquibase-core` égal au condensat publié sur la release GitHub.
**Rien n'est exécuté avant vérification** (second passage du 2026-09-28) : le plugin qui
résout ces jars (`maven-dependency-plugin` 3.8.1, épinglé dans `pom.xml`) et toute sa
fermeture — 219 `.jar`/`.pom`, liste exacte `plugins.sha256` — sont posés dans le dépôt
local par `curl` et contrôlés par `sha256sum -c` AVANT le premier `mvn` ; le plugin est
appelé par ses coordonnées complètes et le dépôt de plugins du `pom.xml` est injoignable,
si bien qu'un fichier de plugin absent de la liste fait échouer le build au lieu d'être
téléchargé (même montage dans `beam-java`, même `plugins.sha256`). Rejoué hors Docker
(extraction du `RUN` tel qu'écrit, JDK 17, Maven 3.9.16) : 12 jars = `lib.sha256` ;
empreinte du plugin faussée → arrêt avant Maven ; `plexus-archiver` retiré de la liste →
« Could not find artifact … in central (file:///nonexistent/…) ». Jar du plugin : sha1
égal à celui de Central, signature PGP valide (clé du `KEYS` d'Apache Maven).
Lanceur `/usr/local/bin/liquibase` : il appelle `LiquibaseLauncher`, comme le script
officiel, et non `LiquibaseCommandLine` — celle-ci ignore `--classpath` et la clé
`classpath:` du `--defaults-file` (« Cannot find database driver: org.h2.Driver », mesuré au
premier build du 2026-09-28) : aucun pilote hors image n'aurait pu être chargé.
`LIQUIBASE_ANALYTICS_ENABLED=false`. Mot de passe par
`LIQUIBASE_COMMAND_PASSWORD` (unseal), jamais dans la ConfigMap. Pilotes propriétaires
(Oracle, SQL Server, DB2) non inclus.

**MySQL passe par MariaDB Connector/J** (2026-11-12, `fix/liquibase-pilote-mysql`). Jusque-là
le backend rendait pour MySQL `com.mysql.jdbc.Driver` + `jdbc:mysql://`, absents de l'image
(« Cannot find database driver », mesuré) ; il rend désormais `org.mariadb.jdbc.Driver` +
`jdbc:mariadb://` (`JdbcUtils`, comme graal-api depuis l'ADR 0070) — le pilote MariaDB
n'accepte `jdbc:mysql:` qu'avec `permitMysqlScheme` (`Configuration.acceptsUrl`, sources
3.5.10). **Aucun jar ajouté** : `lib.sha256` est inchangé. Licences, relues le 2026-11-12 :
- MariaDB Connector/J 3.5.10 : `LGPL-2.1-or-later` (pom de Maven Central) ; jar non modifié,
  chargé tel quel, source publique — redistribuable dans une image publique.
- MySQL Connector/J (`com.mysql:mysql-connector-j`, pom 9.5.0 de Maven Central) : « GNU General
  Public License, v2 with Universal FOSS Exception, v1.0 ». L'exception
  (<https://oss.oracle.com/licenses/universal-foss-exception/>) dispense seulement le logiciel
  LIBRE qui l'utilise de passer sous GPL ; le jar lui-même reste GPLv2 : le redistribuer dans
  `graal-runtime` (projet Harbor public) imposerait à chaque tirage les obligations de la GPLv2
  (source ou offre écrite). Pas d'apport technique en face : écarté, comme pour graal-api.

Prouvé en local le 2026-11-12 (image de ce dossier, conteneur non-root `--cap-drop=ALL
--read-only`) : changelog public `graalsystems/examples` `database_migration_example`
(commit `a1e66f95`) contre `mysql:8.4` (8.4.13) et `mariadb:11.4` (11.4.13) servis en TLS
comme une base gérée, compte `graal_migrate` aux droits du conteneur `accounts`, URL
`sslMode=verify-full&serverSslCert=<PEM>` (certificat épinglé EN LIGNE) ; `status`, `update`
(2 changesets), `execute-sql` de `DATABASECHANGELOG`, relue par le superutilisateur ; second
`update` : 0 ; un certificat étranger est refusé (« unable to find valid certification
path »). PostgreSQL 17 en témoin : inchangé. Deux défauts trouvés et corrigés au gabarit
`run.sh` : la relecture `FROM databasechangelog` (minuscules) échouait sur MySQL et MariaDB
(« Table … doesn't exist ») ; et le pilote MariaDB remet `password=<valeur>` dans
`DatabaseMetaData.getURL()` dès que l'URL porte un paramètre, que `liquibase status` imprime :
toute sortie de Liquibase passe par un filtre qui masque la valeur littérale.

### beam-java

Pilote Beam Java (§3.22) : JRE 17, Beam 2.76.0 (SDK, DirectRunner, FlinkRunner 1.20, E/S
S3 par le SDK AWS v2) dans `/opt/beam/lib` (247 jars, liste exacte `lib.sha256`). Un jar
« fat » n'a besoin que du JRE ; un jar mince : `-cp "/workspace/files/<jar>:$BEAM_CLASSPATH"`.
Netty aligné en 4.1.139 (4.1.132 jusqu'au 2026-10-15) par `netty-bom` (sinon `netty-handler` 4.1.108). Plugin Maven
vérifié AVANT exécution, comme `liquibase` (même `plugins.sha256`) ; étape `deps` rejouée
hors Docker : 247 jars = `lib.sha256`, fichier de plugin manquant → échec. Le runner Flink
de Beam tire le client Flink 1.20.3 (cluster en 1.20.5, même mineure) ; SDK AWS v2
2.20.162, ancien, imposé par Beam. La comparaison à `lib.sha256` trie en `LC_ALL=C` :
l'image maven pose `LC_ALL=en_US.UTF-8`, dont la collation rangeait `protobuf-java` avant
`proto-google-*` et faisait échouer le premier build sur une liste pourtant identique
(même correctif dans liquibase et jvm-builder).

### beam-python

Pilote Beam Python (§3.22) : Python 3.11 + `apache-beam[aws]` 2.76.0 (36 paquets, verrou
à empreintes) + JRE 17 + **serveur de jobs Flink préchargé**
(`BEAM_FLINK_JOB_SERVER_JAR`) : sans `--flink_job_server_jar`, le SDK le télécharge au
démarrage, ce que l'egress fermé de `graal-run` interdit.

### polars-duckdb

Runtime des jobs low-code exportés en **Polars** et en **SQL DuckDB** (2026-10-27,
`lowcode/README.md`, « Exports Polars et DuckDB »). graal-api y lance `src/code.py` sur le chemin
des jobs python (`python.run.sh`), le code arrivant par l'init-container low-code ; clé
`graal.runtime.images.polars-duckdb` (`GRAAL_RUNTIME_IMAGE_POLARS_DUCKDB`, chart
`api.runtimeImages.polars-duckdb`), vide = 501 `runtime-image/polars-duckdb`.

**Image dédiée plutôt qu'un ajout à `python`** (mesuré le 2026-10-27) :
- *taille* : polars, duckdb et httpfs pèsent 293 MB ; `python` (688 MB) passerait à ~980 MB pour
  TOUS les jobs Python, notebooks compris, qui n'en ont pas besoin. L'image dédiée fait 428 MB ;
- *CVE* : deux roues autonomes (Rust, C++ : aucune bibliothèque système), plus l'extension httpfs ;
  scan local Trivy 0.75.0 (base hors ligne) : 0 CRITICAL côté Python, les 5 CRITICAL de Debian 12 sont
  ceux de `python` (même digest de base), déjà couverts par `.trivyignore.yaml` (CVE-2023-45853,
  CVE-2025-7458, CVE-2026-13221) ;
- *signature, cycle* : se construit, se scanne et se signe seule (Trigger
  `graal-runtime-polars-duckdb-trigger`), sans republier `python` que tirent tous les jobs.

**httpfs préinstallée** : `graal-run` n'a pas de sortie réseau. Le fichier publié par DuckDB pour
`v1.5.6/linux_amd64` est téléchargé au build, vérifié par **sha256 figé** puis par la **signature de
DuckDB** au `LOAD` (contrôle de build, `allow_unsigned_extensions` reste faux), et posé sous
`/opt/duckdb/extensions` (`GRAAL_DUCKDB_EXTENSION_DIRECTORY`). Le lanceur généré lit cette variable et
coupe l'autoinstallation : aucun téléchargement pendant un run. Monter de version de duckdb =
changer `DUCKDB_VERSION` ET `HTTPFS_SHA256` (relever le sha256 du `.gz`).

**Dépendances par le cache de la plateforme** : `ARG PIP_INDEX_URL` (Artifact Keeper sur build,
passé par `kaniko-build`), verrou à empreintes `--no-deps --require-hashes --only-binary=:all:` ;
l'extension httpfs, elle, vient de `extensions.duckdb.org` (pas de dépôt générique dans le cache),
contrôlée par son sha256.

**Polars et S3** : le code généré lit par `scan_csv` / `scan_parquet` (client natif object_store) ;
`read_csv` exigeait fsspec pour `storage_options` (constaté par ce smoke sur MinIO, corrigé dans le
moteur le même jour).

### jvm-builder

Init `compile` du lowcode en mode flink (§3.4) : JDK 17 + Maven 3.9.16 + **dépôt hors
ligne** (`/opt/graal/maven-repo`, 2057 `.jar`/`.pom` figés dans `repo.sha256` — 2468 avant le 2026-10-15), amorcé au
build par les deux projets de `seed/` (le pom du générateur lowcode, versions remplacées
par le profil « graal » de `settings.xml` — 1.17.0 → Flink 1.20.5, JDBC
3.4.0-1.20, PostgreSQL 42.7.13 —, et un pipeline Beam 2.76.0 autonome). À l'exécution,
Maven lit ce dépôt en lecture seule par `maven.repo.local.tail` (la propriété
`aether.chainedLocalRepository.paths` est ignorée par Maven 3.9, vérifié) et n'écrit que
dans `~/.m2` et `/workspace`. Pour ajouter une dépendance : l'ajouter à un projet de
`seed/`, reconstruire, régénérer `repo.sha256` — résolution EN LIGNE des deux projets de
`seed/` dans l'image maven du Dockerfile (settings.xml sans `maven.repo.local.tail`,
`offline=false`), puis `find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | LC_ALL=C sort -z | xargs -0 sha256sum`
(aucun `maven-metadata*.xml` ne doit apparaître). Fait le 2026-10-15 : le gabarit lowcode ne
tire plus hadoop-client, hadoop-aws (SDK AWS, ~690 MB) ni flink-test-utils, inutiles au code
Flink généré (API Table seule) ; image 1,67 → 0,83 GB.

**2026-11-11 : maven-shade-plugin 3.1.1 → 3.6.2** dans le pom du générateur lowcode Flink (et
`seed/lowcode-flink`) : la 3.1.1 tirait `maven-core` 3.0 (CVE-2021-26291) et
`maven-shared-utils` 3.1.0 (CVE-2022-29599), avec tout le cœur de Maven 3.0. La 3.6.2 était
déjà dans le dépôt (projet Beam) : `repo.sha256` régénéré comme ci-dessus, **2057 → 1941
fichiers, rien d'ajouté** (116 retirés). Les deux exceptions sont levées. Reste
`netty-handler` 4.1.108 (CVE-2026-75595), tiré dans le projet Beam par
`software.amazon.kinesis:amazon-kinesis-client` 3.0.1, dépendance de
`beam-sdks-java-io-amazon-web-services2` 2.76.0 (`mvn dependency:tree`, 2026-11-11).

**Rien n'est exécuté avant vérification** (second passage du 2026-09-28) : l'étape `seed`
téléchargeait et EXÉCUTAIT les plugins (compiler, shade, surefire…) avant de comparer le
dépôt à `repo.sha256`. Désormais les 2468 fichiers de `repo.sha256` sont posés par `curl`
depuis Maven Central et contrôlés par `sha256sum -c` AVANT le premier `mvn`, puis les deux
projets de `seed/` sont construits **hors ligne** (`-o`) : un fichier absent de la liste fait
échouer le build au lieu d'être téléchargé ; le dépôt final est recomparé à la liste.
Rejoué hors Docker (`RUN` extrait tel quel, JDK 17, Maven 3.9.16) : 2468 fichiers posés et
vérifiés, deux jars produits hors ligne, dépôt final = `repo.sha256`, aucun autre fichier ;
`maven-compiler-plugin` retiré → « Cannot access central … in offline mode ». Usage à
l'exécution rejoué aussi (dépôt en queue et en lecture seule, `settings.xml` de l'image,
`~/.m2` vide) : les deux projets se construisent, rien n'est écrit dans `~/.m2`, dépôt
intact. Les fichiers du dépôt ne portent plus de `_remote.repositories` : Maven les tient
pour installés localement, ce qui ne change rien en lecture hors ligne (vérifié).
Premier build (2026-09-28) : `curl --create-dirs` crée ses répertoires en 0750 (root), si
bien que 10001 ne lisait pas le dépôt et que `mvn`, hors ligne, réclamait
`maven-clean-plugin` au réseau ; `chmod -R a+rX,go-w` après la vérification finale. Aussi :
`--retry 5 --retry-all-errors` (« curl: (18) Transferred a partial file » sur 16 transferts
parallèles) et tri en `LC_ALL=C`.

### knime

Type `knime` (§3.14) : **KNIME AP 5.8.4** (archive Linux officielle, sha256 publié par
KNIME vérifié — `2930501a…4244c` —, JRE 17.0.5 embarqué), en batch sans IHM. Extensions :
celles de l'archive de base seulement (en ajouter demande le directeur p2 contre le site de
KNIME, sans somme de contrôle stable). `libx11-6` : le lanceur natif y est lié, même en
`-nosplash`.

Pourquoi 5.8.4 et non 5.12.0 : 5.12.0 sortait en 5, « KNIME Batch Executor is not
installed ». Depuis 5.9, le batch est une extension séparée, et KNIME a annoncé la fin de
l'exécution batch au 13 avril 2026 : « for all versions >= 5.9 there won't be any option to
download and install the Batch functionality any longer ». Source : forum KNIME, « Batch
execution no longer supported », https://forum.knime.com/t/batch-execution-no-longer-supported/91773,
lu le 2026-09-28. L'extension n'est pas non plus dans le site de mises à jour 5.12
(contenu p2 relu). **5.8.4 est la dernière 5.8.x publiée** (5.8.5 absente de
download.knime.org, relevé le 2026-09-28) ; décision de Vincent : garder le type en
rétrogradant. Ne pas monter en 5.9+ sans remplacer le batch.

Cinq ajouts à `knime.ini`, tous exigés par un échec mesuré :
- `--launcher.appendVmargs` : sans lui, un `-vmargs -Xmx…` en ligne de commande (fiche
  §3.14, `knime.run.sh.ftl:27`) REMPLACE les `--add-opens` dont KNIME a besoin ;
- `-Djava.awt.headless=true` ;
- `-Dorg.knime.js.cef.skip_windowless_chromium_initialization=true` : sinon KNIME 5.8 démarre
  un Chromium au chargement du premier workflow, et le batch meurt en `UnsatisfiedLinkError`
  (libwayland-client, nss, gtk…) ;
- `-Dosgi.configuration.area=/tmp/knime-configuration` : OSGi y extrait puis charge
  `libsnappyjava.so` ; dans `~/.eclipse` sur un HOME noexec : « failed to map segment » ;
- et, côté paquets, `libfreetype6`, fontconfig et `fonts-dejavu-core`, qu'exige le JRE dès
  qu'un nœud mesure du texte (écriture Excel).

Smoke : sans aucune option, le BatchExecutor 5.8 affiche l'usage et sort en **0** ; le smoke
passe donc les options de la fiche sans `-workflowFile` et exige le code 2. Puis un vrai
workflow de l'archive tourne en batch (code 0).

### dask, ray

Une image pour les trois rôles (local, scheduler/head, workers ; §3.7, §3.8), sur le
socle `python:3.12-slim-trixie` commun à la famille Python, verrou complet à empreintes.
dask : `bokeh` sert le tableau de bord du scheduler (8787) ; le script local doit être un
fichier ou un module (un `__main__` lu sur stdin fait échouer les workers « spawn » ; le
run réel écrit son lanceur dans `/tmp/graal_dask_run.py`, conforme ; mode local livré le 2026-10-02, D1 v1.1). ray : roue officielle
`ray[default]` (tableau de bord et API de jobs sur 8265), pas l'image `rayproject/ray`
(Ubuntu + conda, uid 1000) ; `RAY_USAGE_STATS_ENABLED=0` ; le smoke utilise
`--shm-size=512m`, rôle du volume shm du §2.6. Depuis le 2026-10-19 (lot 0 du catalogue), les deux
embarquent `pyiceberg[pyarrow,s3fs,sql-sqlite]==0.12.0` (ray : `+pandas`) et le correctif de la signature
distante ; les verrous sont complétés avec `--exclude-newer 2026-10-05` (versions déjà verrouillées
gardées). Les smokes montent le module `graal` du dépôt (`backend/…/templates/graal_catalog.py`) :
dask, `read_table_dask` sur 3 fichiers = 3 partitions lues par 2 workers ; ray, table relue par une
tâche Ray.

### python-ml, pytorch-gpu, tensorflow-gpu

`tensorflow`, `pytorch`, `xgboost` (§3.10, §3.11, §3.13) : TensorFlow 2.21.0 / Keras
3.15, torch 2.13.0, xgboost 3.3.0, scikit-learn 1.9.1, LightGBM 4.7.0, MLflow 3.18.0 (depuis le 2026-11-07), mêmes
versions partout.

**CPU, `python-ml`** : les deux frameworks ensemble. `tensorflow-cpu`, torch de l'index
CPU de PyTorch, `xgboost-cpu` ; pas de triton, donc pas de conflit.

**GPU, une image par framework profond** (2026-09-28) : l'ancienne `python-ml-gpu`, qui les
mettait ensemble, mourait en erreur de segmentation dès l'entraînement torch :
- `torch.optim.SGD` importe `torch._dynamo`, qui importe `triton` ;
- charger l'extension C de triton APRÈS TensorFlow, dans le même processus, plante :
  `import tensorflow; import triton` suffit ;
- triton importé en premier, tout passe : ce n'était qu'un diagnostic. Imposer un ordre
  d'import au code de l'utilisateur n'est pas une correction.

Les deux images :

| Image | Types | Contenu propre | Réglages mesurés |
|---|---|---|---|
| `pytorch-gpu` | `pytorch`, `xgboost` | torch `+cu129`, triton, xgboost CUDA | gcc, libc6-dev et python3.12-dev épinglés : `torch.compile` fait compiler un module C par triton (« Failed to find C compiler » sans eux) ; `TRITON_CACHE_DIR=/tmp/triton-cache` (les `.so` compilés y sont chargés, /tmp est le seul chemin garanti exécutable) |
| `tensorflow-gpu` | `tensorflow` | `tensorflow[and-cuda]`, xgboost CUDA, PyPI seul | `LD_LIBRARY_PATH` vers `nvidia/cusolver/lib` : sans lui, « Could not load dynamic library 'libcusolver.so.11' » et AUCUN GPU enregistré |

Les deux ont en commun :
- sklearn, LightGBM et MLflow ;
- le socle `nvidia/cuda:12.9.1-base` (et non `-cudnn-runtime`, ~3 GB de doublons) ;
- les bibliothèques CUDA en roues `nvidia-*-cu12` ;
- Python 3.12 d'Ubuntu dans un venv (`/opt/venv`, PEP 668), pilote hôte ≥ 575.

Les verrous ont été régénérés sous contrainte de l'ancien verrou commun : aucune version ne
change.

Smoke : `python-ml/smoke.sh` prend `ML_FRAMEWORKS`. Chaque variante GPU l'appelle avec son
framework ; celui qui manque doit être ABSENT de l'image (et triton présent seulement avec
torch GPU). Sans GPU, `torch.cuda.is_available() == False` est accepté ;
`SMOKE_GPU=device=1` ajoute la passe réelle :
- pytorch-gpu : torch avec convolution cuDNN, `torch.compile`, xgboost `device=cuda` ;
- tensorflow-gpu : Keras et Conv2D sur GPU, xgboost `device=cuda`.

La roue TensorFlow est construite pour CUDA 12.5.1, capacités jusqu'à `compute_90` : sur
sm_120 (Blackwell), les noyaux sont compilés à la volée depuis le PTX (avertissement « could
take 30 minutes », mesuré à 16,6 s pour le smoke). `MPLCONFIGDIR=/tmp/matplotlib` et
`GIT_PYTHON_REFRESH=quiet` évitent les avertissements en rootfs figé sans git.
`graal_xgboost_tracker` et `graal.xgboost_args()` (§3.13) ne sont pas dans les images.

### mxnet

Voir l'avertissement « Versions figées ». numpy épinglé à 1.23.5 (mxnet 1.9.1 utilise
des alias retirés en 1.24) ; `libquadmath0` ajouté après un premier échec trouvé par
`ldd`. Rôles ps-lite par `DMLC_ROLE`, posé par l'entrypoint du run.

### dbt

dbt-core 1.11.15 + `dbt-trino` 1.10.5 (`method: jwt`, jeton par
`env_var('GRAAL_TRINO_TOKEN')`) + `dbt-postgres` 1.11.0. `profiles.yml` vient de la
ConfigMap du run (`--profiles-dir /opt/graal/run`, lecture seule), jamais de l'image.
`DBT_SEND_ANONYMOUS_USAGE_STATS=False` (sinon dbt écrit `.user.yml` dans le
`--profiles-dir`) et `DBT_VERSION_CHECK=False`. `dbt --version` interroge quand même
PyPI (« Could not determine latest version ») ; les commandes du run, non.

### airflow

Exécution d'un DAG DANS le processus (§3.16) : Airflow 3.3.2 + fournisseurs common-sql,
trino et amazon, 163 paquets résolus sous `constraints-3.3.2/constraints-3.12.txt`. Pas
l'image `apache/airflow` (uid 50000/gid 0, dumb-init, outillage serveur).
`AIRFLOW_HOME=/tmp/airflow`, `AIRFLOW__CORE__DAGS_FOLDER=/workspace/files/dags`,
`AIRFLOW__CORE__LOAD_EXAMPLES=False` ; connexions par l'unseal (`AIRFLOW_CONN_<ID>`).

### kafka, pulsar

Streams (§4.4) et fonction `pulsar` (§3.26), reconstruits depuis les images officielles.
kafka : `/opt/kafka/config` pointe vers `/tmp/kafka/config` (les scripts amont y écrivent
la configuration finale ; originaux dans `/opt/kafka/config.dist`, recopiés par
`graal-kafka-start`) ; `LOG_DIR` dans `/tmp`, sinon le journal GC fait tomber la JVM ;
`KAFKA_NODE_ID` = ordinal du pod si absent et `POD_NAME` posé. pulsar : renuméroté de
10000:0 à 10001:10001 ; `/pulsar/logs` pointe vers `/tmp/pulsar/logs` parce que
`bin/function-localrunner` ignore `PULSAR_LOG_DIR` ; données sous `/pulsar/data` (le
volume du StatefulSet). curl vient du socle de pulsar (8.21.0-r0, relevé par `crane export`
au digest du FROM ; pas de contrôle de version au build, pour
ne pas invalider le smoke passé) : la boucle de disponibilité du smoke n'aboutit que si un
`curl` lancé DANS le conteneur répond. kafka installe le sien (`curl=8.23.0-r0` depuis le 2026-11-05 : Alpine 3.23 ne publie plus 8.22.0-r0).

### mlserver, tfserving, torchserve

Serving (§4.3), le serveur n'écoute que sur 127.0.0.1 derrière `guard`, sauf TF Serving.
- mlserver : MLServer 1.7.1 et runtimes sklearn, xgboost, lightgbm, mlflow ; HTTP V2 sur
  8080, gRPC sur 8081. `uvloop==0.21.0` (version du `poetry.lock` amont) : la 0.22 fait
  mourir les workers d'inférence (« There is no current event loop »). `pandas<3` par
  prudence. Tag local reconstruit le 2026-09-28 après la remise en service (uvloop 0.21.0,
  verrou à empreintes) : SMOKE OK. Verrou : `requirements.lock`, les MÊMES 129 versions
  qu'avant, désormais à empreintes (`--no-deps --require-hashes --only-binary=:all:`, puis
  `pip check`). Rejoué hors Docker le 2026-09-28 (daemon indisponible) : 129 roues cp312
  manylinux ≤ 2.40 vérifiées, installation stricte hors ligne dans un venv 3.12, `pip
  check` propre, `mlserver start` sur le modèle du smoke → « Loaded model 'lin'
  successfully », `/v2/models/lin/infer` x=10 → 21.0 (x=3 → 7.0), écoute sur 127.0.0.1
  seulement ; même venv avec uvloop 0.22.1 → « There is no current event loop », aucun
  modèle chargé. `xgboost` 3.4.1 tire `nvidia-nccl-cu13` 2.32.3 (305 Mo, inutile sur CPU) :
  sa licence est **BSD-3-Clause** (et Apache-2.0 pour NVTX), lue dans le `License.txt` de
  la roue — rien de propriétaire, contrairement à ce que laissait entendre la note de
  `python-ml`.
- tfserving : TF Serving 2.20.0 n'a **aucune** option d'adresse d'écoute
  (`--help` : seulement `--port`, `--rest_api_port`, `--grpc_socket_path`) — le REST
  reste sur `0.0.0.0:8080`, protégé par le réseau seulement ; le gRPC TCP est coupé
  (`--port=0`) et servi sur une socket UNIX dans `/tmp`. Vérifié au smoke : le REST démarre
  avec `--port=0` et répond.
- torchserve : voir « Versions figées ». Jeton TorchServe coupé (l'authentification est
  celle de `guard`), `--ncs`, journaux et métriques dans `/tmp`. Deux verrous à
  empreintes, **un index chacun** : `torch.lock` (torch 2.14.0+cpu, index CPU de PyTorch
  seul, `--no-deps`) et `requirements.lock` (17 paquets, PyPI seul, dépendances de torch
  comprises) — plus de `--extra-index-url` ni d'`unsafe-best-match`. Smoke rejoué HORS
  Docker le 2026-09-28 (venv Python 3.12, Java 25 de l'hôte au lieu du 21 de l'image) : il
  a trouvé **deux défauts**, corrigés : (1) le worker importe `yaml` (`ts/utils/util.py`),
  que la roue torchserve ne déclare pas → chaque worker mourait, aucun modèle chargé :
  `pyyaml` ajouté ; (2) sur un hôte à GPU visibles, le collecteur de métriques système
  importe `nvgpu` et journalise une trace par minute : `number_of_gpu=0` dans
  `config.properties`. Ensuite : READY, `/ping` Healthy, x=10 → 21.0, métriques CPU
  collectées, aucune erreur ; les cinq ports (HTTP 8080-8082, gRPC via
  `grpc_*_address`) sur 127.0.0.1 seulement — clés `grpc_*_address` confirmées. Confirmé
  dans l'image reconstruite : OpenJDK 21.0.12.1, mêmes résultats (SMOKE OK). Depuis le
  2026-11-11, le JRE est **Azul Zulu 21.0.13.0.3** (archive cdn.azul.com, sha256 épinglé) et
  non plus `openjdk-21-jre-headless` de Debian : CVE-2026-114820 (JSSE, CRITICAL) n'était
  corrigée ni dans trixie-security ni dans Temurin GA. Revenir au paquet Debian quand
  trixie-security publie 21.0.13.0.3 ou plus. SMOKE OK, trivy 0 CRITICAL brut.

### rstudio, superset, metabase, grafana, zeppelin

Espaces de travail (§4.2), tous sur `127.0.0.1:<port>` derrière `guard`, métadonnées
éphémères dans `/tmp`. curl : rstudio et zeppelin l'installent à version exacte ; superset
(`7.88.1-10+deb12u15`, dpkg), metabase et grafana (`8.22.0-r0`, apk) le tiennent de leur socle
et le build **vérifie** cette version puis exécute `curl --version` (troisième passage ;
contrôles rejoués hors Docker contre les bases dpkg et apk des socles, le `sh` et l'`awk`
BusyBox du socle Alpine compris, version faussée refusée).
- rstudio : ni s6, ni PAM, ni root — `rserver` sous 10001 avec
  `--server-user=$(id -un)` et `--auth-none=1`, base SQLite, clé de cookie et PID dans
  `/tmp/rstudio-server`, journaux sur stderr (le montage documenté par rocker pour
  Singularity et HPC). **Non-root prouvé** au premier build (2026-09-28) : `rserver` et la
  rsession tournent sous 10001, racine en lecture seule, `client_init` 200 — le repli (R
  dans `jupyter` ou code-server) n'est plus nécessaire. Le smoke présente un agent de
  navigateur : `rserver` renvoie les autres clients vers `/unsupported_browser.htm` sans
  cookie.
- superset : gunicorn (le `run-server.sh` amont) et non `superset run`, qui est le
  serveur de DÉVELOPPEMENT Flask cité au §4.2. `superset_config.py` : SQLite dans
  `/tmp/superset`, et un middleware WSGI qui ne croit l'en-tête d'identité
  (`X-Graal-User` par défaut, `GRAAL_USER_HEADER`) que depuis 127.0.0.1. Aucune
  `SECRET_KEY` dans l'image : sans `SUPERSET_SECRET_KEY`, une clé est générée par pod.
  Superset 6.1 monte SA vue de connexion (formulaire SPA) quel que soit `AUTH_TYPE` : au
  premier build, `/login/` rendait 500 et REMOTE_USER n'était jamais lu.
  `GraalSecurityManager` (`register_superset_auth_view = False`, crochet prévu par
  Superset) rend la main à la vue REMOTE_USER de Flask-AppBuilder ; `RECAPTCHA_PUBLIC_KEY`
  posée vide (lue par toute page SPA quand l'inscription est active).
- metabase : `java -jar` direct sous 10001, H2 et greffons dans `/tmp/metabase`,
  télémétrie coupée. Dernière stable (0.64 en bêta).
- grafana : renuméroté de 472:0 à 10001:10001 ; données et journaux dans
  `/tmp/grafana`. L'authentification JWT native (§4.2 : `GF_AUTH_JWT_*`, en-tête
  `X-Graal-Assertion`, `iss` et `aud` attendus) se pose au déploiement, pas dans l'image.
- zeppelin : pas l'image officielle (Ubuntu 20.04, conda Python 3.9 et R, 707 MB) ;
  archive netinst 0.12.1 (sha512 vérifié) sur Temurin 11. Interpréteurs gardés : md, sh,
  python, angular ; lanceurs K8s, Yarn, Docker et Cluster retirés,
  `ZEPPELIN_RUN_MODE=local` : **aucun pod ne peut être créé**. Notes dans
  `/workspace/notebook`. **Écoute** : Zeppelin 0.12.1 ouvre ses serveurs Thrift par
  `new TServerSocket(port)`, sans adresse, sur toutes les interfaces : le serveur
  d'événements du serveur (RemoteInterpreterEventServer) et un serveur par processus
  d'interpréteur (RemoteInterpreterServer). Aucune option ne change cette adresse (bytecode
  relu ; `ZEPPELIN_LOCAL_IP` ne règle que l'adresse ANNONCÉE). La passerelle py4j de
  python écoute, elle, sur l'IP du conteneur. Fermés DANS L'IMAGE (2026-09-28), sans
  NetworkPolicy :
  - `ZEPPELIN_LOCAL_IP=127.0.0.1` ;
  - `zeppelin.python.gatewayserver_address=127.0.0.1` dans l'`interpreter-setting.json`
    de python ;
  - `bind-loopback.so` en `LD_PRELOAD` (source `zeppelin/bind-loopback.c`, compilée dans
    une étape du build) : un `bind()` TCP sur l'adresse quelconque devient 127.0.0.1, le
    reste passe tel quel.

  Le smoke exige, interpréteurs vivants, que toutes les sockets en écoute soient sur la
  boucle locale. Il en relève 5 ; l'image d'avant ne passe pas ce contrôle.

  **Jackson 1 retiré de `lib/` (2026-11-11)** : `jackson-mapper-asl` et `jackson-core-asl` 1.9.13
  (CVE-2019-10202, CRITICAL, sans version corrigée). Sur les 244 jars de `lib/` et ceux des
  interpréteurs gardés, seul `frontend-plugin-core-1.6` référence `org/codehaus/jackson`, dans
  la seule classe `NPMInstaller` : installer node/npm depuis Internet pour construire un
  paquet Helium, impossible sans egress. Le build échoue si un autre jar en dépend. Prouvé :
  `smoke.sh` OK (`%sh` et `%python` = 42, 5 sockets sur la boucle locale), `GET
  /api/helium/package` 200, aucun `NoClassDefFoundError` ni `ERROR` au journal, Trivy 0.76.1
  sans exception : reste seulement jinjava (CVE-2026-25526).

### mlflow

Le serveur de suivi **MLflow OSS 3.16.1** (3.18.0 depuis le 2026-11-07 : CVE-2026-116692, cinq migrations de base jouées au démarrage) de la plateforme (décision D3, revue du
2026-09-28 R2.7) : ce n'est pas une image de charge utilisateur, mais elle suit les
conventions du dossier (non-root, tini, verrou à empreintes, rootfs figé) et son cycle de
publication (Trigger, tags de SHA seulement). Rien de confidentiel dedans : le projet public
`graal-runtime` convient.

- **Jamais exposé** : le chart ne pose qu'un Service `ClusterIP` ; le client `mlflow` vise
  graal-api (`MLFLOW_TRACKING_URI=https://app.<domaine>/mlflow/<locataire>/<projet>`,
  `MLFLOW_TRACKING_TOKEN=<jeton graal>`), qui authentifie, impose le projet et relaie.
- `graal-mlflow.sh` : `MLFLOW_BACKEND_STORE_URI` (**sans** mot de passe — libpq lit
  `PGPASSWORD`) et `MLFLOW_ARTIFACTS_DESTINATION` (`s3://<bucket>/…`, artefacts servis par
  le serveur : le client n'a jamais de clé S3). Base vide : le serveur l'initialise ; base
  existante : `mlflow db upgrade` avant le démarrage (le serveur refuse sinon un schéma en
  retard). `MLFLOW_DB_UPGRADE=false` coupe la migration.
- `MLFLOW_SERVER_ALLOWED_HOSTS` : l'intergiciel de sécurité de MLflow 3 refuse un en-tête
  `Host` inconnu ; le chart y pose le nom du Service interne.
- **psycopg 3, pas psycopg2** : depuis SQLAlchemy 2.1, `postgresql://` charge `psycopg` ;
  avec `psycopg2-binary` seul, le serveur tombait au démarrage (`No module named
  'psycopg'`, mesuré le 2026-09-30).
- Non vérifié par le smoke : le chemin S3 (prouvé par la preuve de bout en bout, derrière
  graal-api, contre SeaweedFS) ; le rendu `--workers` sous la limite CPU du conteneur.

### trino

**Pas une image de workload** : le Trino de la PLATEFORME (ADR 0020, `deploy/graal`
`trino.image`), placé ici parce que c'est la chaîne qui reconstruit, scanne, signe et publie
(`graal-runtime/trino:<SHA>`). Dérivé de la copie octet pour octet `graal/trino:483`
(le contrôle des miroirs de la CI refuse un `FROM` désynchronisé). Une seule différence avec l'amont : les **418 jars netty 4.2.16.Final** des
15 greffons (46 artefacts, classificateurs natifs compris) deviennent **4.2.18.Final**, téléchargés de
Maven Central et vérifiés contre `netty.sha256` (sha256 ; sha1 publié contrôlé au relevé). Motif :
CVE-2026-75595 (netty-handler, corrigé en 4.2.17), dont l'exception de `.trivyignore.yaml` expirait le
2026-10-17 sans Trino 484 publié (Docker Hub relu le 2026-10-05 : 483 est la dernière).

Écarts VOULUS aux conventions ci-dessus : identité `1000:1000` (celle de l'amont et de
`trino.runAsUser` du chart, pas 10001), entrypoint amont `run-trino` (pas de tini : Trino est un
serveur longue durée, un seul processus Java), pas de `/workspace`. ⚠️ L'amont TRONQUE les noms
longs (`i...y_netty-transport-native-epoll-…-linux-x86_64.jar`) : le remplacement garde le préfixe
tel quel ; une recherche limitée à `io.netty_*` manque précisément l'epoll x86_64 de nos nœuds.

Mesuré le 2026-10-05 (base `trinodb/trino@sha256:db58cc93…`, même manifeste amd64) : build vert,
`smoke.sh` vert (0 netty 4.2.16, 418 en 4.2.18, uid 1000, table Iceberg écrite et relue,
`sum = 3`), Trivy 0 CRITICAL. Monter Trino : changer `trino.env` (SOURCE, TARGET, TARGET_DIGEST),
le `FROM` ici, et refaire `netty.sha256` si l'amont n'embarque plus 4.2.16 — ou supprimer ce
dossier si l'amont est corrigé, et revenir à la copie directe.

### polaris

**Pas une image de workload** : le catalogue Iceberg REST de la PLATEFORME (ADR 0087, `deploy/graal`
`polaris.image`), placé ici pour la même raison que `trino` : c'est la chaîne qui reconstruit, scanne,
signe et publie (`graal-runtime/polaris:<SHA>`). Dérivé de la copie octet pour octet
`graal/polaris:1.8.0` (depuis le 2026-11-11 ; le contrôle des miroirs de la CI refuse un `FROM` désynchronisé). Écart à l'ADR 0087 §1 décidé par
Vincent le 2026-11-11 (« Précision du 2026-11-11 » de l'ADR). Une seule différence avec l'amont, la
confiance TLS :

| Quoi | Amont 1.8.0 | Image dérivée |
|---|---|---|
| `ca-certificates` (UBI 9, `ubi-9-baseos-rpms`) | 2025.2.80_v9.0.305-91.el9 — CVE-2026-114406, CRITICAL | **2026.2.92_v9.0.319-90.3.el9_8**, version exacte, vérifiée au build |
| Ancres eMudhra / emSign du magasin système (`trust list --filter=ca-anchors`) | 6 | **0** (5 en liste de blocage `/etc/pki/ca-trust/source/blocklist/`) |
| Racines eMudhra du cacerts du JRE (lien vers `/etc/pki/ca-trust/extracted/java/cacerts`, produit par `update-ca-trust`) | 4 sur 146 entrées | **0** sur 117 |

Le paquet corrigé à lui seul ne suffit pas : il garde cinq ancres emSign, dont « emSign Root CA - G1 »
dans `tls-ca-bundle.pem` et dans le cacerts Java (mesuré le 2026-11-11). Même geste que
`backend/Dockerfile` (openjdk.org/emudhra), à la manière de Red Hat : chaque ancre dont le libellé
correspond au motif `emsign|emudhra|aaa certificate services` est extraite en liste de blocage, puis
`update-ca-trust extract` réécrit tous les magasins dérivés. Garde de build : version du paquet, ancres
système, bundles PEM `tls`/`email`/`objsign`, cacerts du JRE, lien du cacerts — un seul écart et le
build échoue (contrôle négatif rejoué : sans la liste de blocage, « ancre eMudhra restante dans le
magasin système », code 1).

Écarts VOULUS aux conventions ci-dessus : identité `10000:10001` (celle de l'amont, `polaris`, et de
`polaris.runAsUser`/`runAsGroup` du chart ; écrite en numérique), commande amont
`/opt/jboss/container/java/run/run-java.sh` (pas de tini : un seul processus Java longue durée), pas de
`/workspace`. L'outil d'administration (`polaris-admin-tool`, initContainer d'amorce) a sa propre image
dérivée depuis le 2026-11-12 (section suivante).

Mesuré le 2026-11-11 (base `apache/polaris@sha256:347615e7…`, même manifeste amd64 que la copie) :
`docker build` vert et Kaniko v1.23.2 vert (hors cluster) ; `smoke.sh` vert — uid 10000:10001,
paquet, 0 eMudhra partout, PostgreSQL 17 + amorce du realm deux fois (« Bootstrap completed
successfully », puis « 1 realm(s) already bootstrapped »), serveur en authentification externe,
`--read-only --cap-drop=ALL`, `/q/health/{started,ready,live}` 200 sur 8182, 404 sur 8181,
`/api/catalog/v1/config` sans jeton 401 ; Trivy 0.75.0 **sans exception** : 0 CRITICAL (82 HIGH, comme
l'amont : rien d'autre ne change). Le smoke sur l'image amont échoue, comme attendu, sur la version du
paquet. Revenir à la copie directe : supprimer ce dossier et son Trigger, et remettre
`VALUES=deploy/graal/values.yaml:polaris.image` dans `polaris.env`, quand une version > 1.8.0 de l'amont
porte un `ca-certificates` corrigé et aucune ancre eMudhra.

### polaris-admin-tool

**Pas une image de workload** : l'initContainer `bootstrap` de Polaris (`deploy/graal`
`polaris.adminToolImage`), qui crée le schéma et le principal `root` du realm. [ADR 0116](../docs/adr/0116-images-derivees-pour-la-confiance-tls.md)
(décision de Vincent du 2026-11-12). Le Dockerfile de `polaris`, à la base près : la copie
`graal/polaris-admin-tool:1.8.0` au même digest (depuis le 2026-11-12). Même tableau que `polaris` : `ca-certificates` 2025.2.80 →
**2026.2.92**, ancres eMudhra du magasin système → **0** (5 en liste de blocage), cacerts du JRE **0** sur 117.

Mesuré le 2026-11-12 (base `apache/polaris-admin-tool@sha256:34dde19b…`, même manifeste amd64 que la copie) :
`docker build` vert (garde passée) ; `smoke.sh` vert — uid 10000:10001 par défaut, paquet, 0 eMudhra partout,
PostgreSQL 17, le script de l'initContainer du chart (secret de root dans un fichier jeté, `-f`) en
`--read-only --tmpfs /tmp --cap-drop=ALL` sans `--user` : « Bootstrap completed successfully », puis « 1 realm(s)
already bootstrapped », 8 tables ; Trivy 0.75.0 **sans exception** : 0 CRITICAL (68 HIGH). Le smoke sur l'amont
échoue sur la version du paquet. Kaniko non rejoué pour ce dossier (même Dockerfile que `polaris`, vert sous
Kaniko v1.23.2 le 2026-11-11).

### keycloak

**Pas une image de workload** : le serveur d'identité de la plateforme (`deploy/keycloak`,
`keycloakx.image`, deux répliques en dev et prod). [ADR 0116](../docs/adr/0116-images-derivees-pour-la-confiance-tls.md).
Dérivé de `quay.io/keycloak/keycloak:26.7.4` tel que le chart le tire (proxy Harbor `quay-proxy`, manifeste
amd64 `sha256:3d911baa…`, index `sha256:82a77884…`). Keycloak est Apache-2.0 : le publier dans le projet public
ne pose pas de question de licence. Une seule différence avec l'amont, la confiance TLS :

| Quoi | Amont 26.7.4 | Image dérivée |
|---|---|---|
| `ca-certificates` (base rpm de l'image, celle que lit trivy) | 2025.2.80_v9.0.305-91.el9 — CVE-2026-114406, CRITICAL | **2026.2.92_v9.0.319-90.3.el9_8** |
| Racines eMudhra / emSign du cacerts de la JVM (`/etc/pki/ca-trust/extracted/java/cacerts`) | 4 sur 146 entrées | **0** sur 117 |
| Bundles PEM `tls`/`email`/`objsign`, répertoire haché d'OpenSSL | emSign présents | **0** (5 ancres en liste de blocage) |

**Pourquoi deux étages.** L'amont est un ubi9-micro : ni microdnf, ni rpm, et son `trust` ne démarre pas
(`libp11-kit.so.0` absente, mesuré) — `update-ca-trust` n'y régénère rien. L'étage `ca` part d'un UBI 9.8 déjà
dans Harbor et déjà tiré par la CI (la copie `graal/polaris:1.8.0`), y met son propre `ca-certificates` à la
version exacte, télécharge le paquet, vérifie sa signature Red Hat (`rpm -K`) et le pose par `rpm --root -U
--noscripts` dans une copie des seuls fichiers de confiance et de la base rpm de Keycloak. Il vérifie par
empreintes que ses sources de confiance sont identiques à celles de la copie, applique la liste de blocage,
extrait, vérifie que le magasin obtenu est identique, puis les gardes (bundles, répertoire haché, cacerts).
L'étage final VIDE `/etc/pki/ca-trust`, `/usr/share/pki` et `/var/lib/rpm` avant d'y copier le résultat
(sinon une entrée du répertoire haché retirée par l'extraction survivrait), et refait la garde avec SA JVM
(`keytool -cacerts`, lien du cacerts). Seul `openssl/ca-bundle.trust.crt` nomme encore les ancres emSign, en
« TRUSTED CERTIFICATE » de rejet explicite : c'est la forme qu'update-ca-trust donne à une liste de blocage.

**Ce qui ne change pas** : `/opt/keycloak` (aucun `kc.sh build` ajouté ; le chart lance `kc.sh start` sans
`--optimized`, qui construit au démarrage comme avec l'amont — « Server configuration updated and persisted »
dans le journal du smoke, identique), l'ENTRYPOINT `/opt/keycloak/bin/kc.sh`, les ENV, `USER 1000` (uid 1000,
gid primaire 0, celui de l'amont et de `podSecurityContext.runAsUser` du chart). Le chart ne pose pas
`readOnlyRootFilesystem` (et `kc.sh start` écrit sous `/opt/keycloak`) : le smoke ne le pose pas non plus.

Mesuré le 2026-11-12 (Docker 29.8.2 ; étage `ca` sur `apache/polaris@sha256:347615e7…`, même manifeste amd64
que la copie) : `docker build` vert, Kaniko v1.23.2 vert hors cluster avec les `--registry-map` de la CI (le
premier essai, `COPY --from=amont / …`, échouait sous Kaniko — « read /proc/1/attr/apparmor/current » — d'où la
copie des seuls fichiers utiles ; l'image produite par Kaniko n'a pas été lancée) ; `smoke.sh` vert — uid 1000:0
par défaut, paquet (base rpm lue par l'outil), 0 eMudhra (cacerts, PEM, répertoire haché), realm `admin` rendu
par `helm template` et importé, thème `graal` monté, PostgreSQL 17, variables et arguments du StatefulSet
(`jdbc-ping`, santé, métriques), `--cap-drop=ALL` sans `--user` : `:9000/health{,/started,/ready,/live}` 200,
découverte OIDC 200 et page de login de `graal-ui` (PKCE) 200 avec `graal.css`, derrière des en-têtes
d'ingress (`X-Forwarded-Proto: https` : le realm est en `sslRequired: all`). Le smoke sur l'amont échoue sur la
version du paquet ; la garde finale rejouée dans l'amont échoue (code 1).

⚠️ **Trivy 0.75.0 sans exception : l'image dérivée de 26.7.4 a encore 4 CRITICAL**, tous dans des jars de
Keycloak et sans rapport avec eMudhra : netty-handler 4.1.136 (CVE-2026-75595), bcprov 1.84 ×2 (CVE-2026-8763),
freemarker 2.3.32 (CVE-2026-84939) — l'amont en a 5 (ceux-là + CVE-2026-114406). Le scan bloquant de la CI
rougira. **Keycloak 26.7.5** les corrige : la même image dérivée avec
`BASE=registry.example.com/quay-proxy/keycloak/keycloak:26.7.5@sha256:6529db34610ce6328824218dce3bbe55c4ba4757bc5c8a09b5a4c746e28b6e9d`
est à **0 CRITICAL** (14 HIGH), `smoke.sh` vert (même liste). 26.7.5 garde 2025.2.80 et ses 4 emSign : la
dérivation reste nécessaire. 26.8.2 (0 CRITICAL, `ca-certificates` déjà corrigé) garde 1 ancre emSign dans son
cacerts. Monter de version est une décision de Vincent (dev puis prod, et `dev/compose.yaml`).

Retour à l'amont : un Keycloak dont le magasin ne porte plus d'ancre eMudhra — supprimer ce dossier et son
Trigger, repointer `keycloakx.image` sur `quay-proxy`. Changer de version de Polaris oblige à reporter le digest
dans `BUILDER` (aucun contrôle ne le rappelle).

### starburst

**Pas une image de workload, et PAS DE TRIGGER** :
Starburst Enterprise 482-e.6, moteur SQL dédié d'un locataire (ADR 0100), armé en dev seulement
(`deploy/graal/values-dev.yaml`, `api.starburst.image`). SEP est propriétaire : la chaîne des images dérivées
publie dans `graal-runtime`, projet PUBLIC, et y pousser serait redistribuer SEP. Et graal-api ne pose un Secret
de pull que pour une image sous `starburst-proxy/`, avec le seul robot `graal-starburst-puller` : une image
dérivée dans un projet privé ne serait pas tirable dans le namespace du client sans changer graal-api
(`STARBURST_PRIVATE_PREFIX`, `graal.datawarehouse.starburst.pull.allowed-usernames`).

Le geste, celui de `backend/Dockerfile` : le JRE est un Temurin 25.0.4.1 sous `/usr/lib/starburst/jvm` (trivy
ne le voit pas) ; son cacerts perd par motif ses 4 entrées emSign (118 → **114**), propriétaire et droits
rétablis (`starburst:root 644`), garde de build. L'image n'a ni grep, ni awk, ni sed (Hummingbird OS) : filtre
en bash. Ni rpm, ni `trust` : le magasin système n'est pas régénérable, et rien dans l'image ne le lit.
`USER 1000:0` (l'amont écrit `starburst:root`, en nom).

Mesuré le 2026-11-12 (base `starburstdata/starburst-enterprise@sha256:45658652…`, manifeste amd64 de l'index
`sha256:60546a09…` de docker.io — le proxy `starburst-proxy` n'a pas été lu, le robot n'étant pas sur ce poste) :
`docker build` vert ; `smoke.sh` vert — uid 1000:0, 114 entrées et 0 eMudhra, rootfs en lecture seule, `/tmp`
et `/data/starburst` en mémoire, sans capacité, SANS licence : `/v1/info` `starting:false`, et
`SELECT count(*) FROM tpch.tiny.nation` = 25. Kaniko et trivy non rejoués (rien n'est publié).

## Ce que les essais ont appris, à reporter dans la conception

Mesuré sur ces images le 2026-09-28 ; rien de ceci n'est encore reporté dans
`orchestrateur-runs.md`.

| § | Constat | Conséquence |
|---|---|---|
| §4.1 | Envoy répond **403**, pas 401, quand seule l'audience diffère | ajuster la doc (« sans jeton valide : 401 ») ou les tests backend |
| §4.1 | aucune route sans authentification dans `guard` | sonde de disponibilité en `tcpSocket` sur 8443 |
| §3.22 | `jobmanager.sh start-foreground -Djobmanager.memory.process.size=…` **ne démarre pas** : un `-D…` collé en 2ᵉ position est lu comme le nom d'hôte | écrire `-D jobmanager.memory.process.size=${GRAAL_MEMORY_MB}m` (séparé) ; `taskmanager.sh` et `standalone-job.sh` acceptent la forme collée |
| §3.9 | les `-D` passés à `flink run -t local` ne configurent PAS les systèmes de fichiers (avec `-Ds3.endpoint`, la requête est partie vers AWS réel) | `s3.endpoint` et path-style dans le `config.yaml` de `FLINK_CONF_DIR` (ConfigMap), AUSSI en mode mono |
| §2.6 | `/tmp` doit être exécutable | `emptyDir`, jamais un tmpfs `noexec` |
| §3.4 (lowcode flink) | toutes les dépendances du pom généré sont en `provided`, or `flink-parquet`, `flink-connector-jdbc` et le pilote PostgreSQL ne sont PAS dans `/opt/flink/lib` | un job lowcode parquet ou JDBC échouera en `ClassNotFound` : passer ces dépendances en `compile` (le dépôt de jvm-builder les a) ou les ajouter à l'image flink |
| §3.20 | Sqoop 1.4.7 incompatible avec Hadoop 3.4 | trancher Q8 : façade Spark JDBC (à écrire côté spark-py et backend) |
| §3.8 | `ray job submit` sort en **1** quand le job échoue (`sys.exit(3)` → 1), 0 s'il réussit | le code du job n'est pas relayé |
| §3.12 | ps-lite fait un bind ZMQ sur `DMLC_PS_ROOT_URI` : un nom d'hôte côté scheduler → « bind failed » | `DMLC_PS_ROOT_URI=$POD_IP` pour le scheduler ; server et worker peuvent viser `scheduler.r-<clé>…` ; scheduler et server sortent seuls en 0 après le worker |
| §3.13 | API xgboost 3.3.0 vérifiée à 2 workers | `RabitTracker(n_workers, host_ip, port=0)` → `.start()` → `.worker_args()` → `collective.CommunicatorContext(**args)` |
| §3.11 | `torchrun --nnodes --node-rank --master-addr --master-port=29500 -m module` vérifié en gloo à 2 nœuds | conforme |
| §3.7 | `Client()` sans argument lit `DASK_SCHEDULER_ADDRESS` | conforme |
| §3.16 | Airflow 3.3.2 : `DagBag` vit dans `airflow.dag_processing.dagbag` (`airflow.models.dagbag` n'a plus que `DBDagBag`), sans `include_examples` ; sans `airflow db migrate` préalable : « no such table: dag » | corriger le script de la fiche ; les journaux des tâches sortent sur la console (point du §12 levé) |
| §4.2 | Superset : `superset run` est le serveur de développement | gunicorn ; `guard` doit poser l'en-tête d'identité et retirer celui du client |
| §4.2 | Metabase OSS n'a pas d'authentification par en-tête, et le SSO JWT est payant | le « compte local créé à l'amorçage » oblige à transmettre un mot de passe à l'utilisateur, contre « aucun secret dans graal-run » : **décision de conception** |
| §4.3 | TF Serving n'a pas d'option d'adresse d'écoute (confirmé) | REST sur `0.0.0.0:8080`, protégé par le réseau seulement (PR 3 et 5) |
| §2.6, résolveur | `RuntimeImageResolver.resolve` suffixe `-gpu` à la RÉFÉRENCE complète (`…/python-ml:<tag>-gpu`), alors que la CI publie des dépôts distincts `graal-runtime-gpu/pytorch-gpu:<sha>` et `graal-runtime-gpu/tensorflow-gpu:<sha>`. **Corrigé** : le résolveur lit les clés `pytorch-gpu` / `tensorflow-gpu` / `xgboost-gpu` (F4.3, lot L05) ; il reste à les renseigner (2026-10-23, dev). Et le suffixe vaut pour TOUT type (`resolve` sert au conteneur principal de chaque job) : `JobManager` et `KubernetesJobSchedulerAdapter` refusent déjà `gpu` pour python, flink, knime, mxnet, xgboost, dbt, ray, airflow, hadoop et docker, mais pas pour spark, dask, tensorflow, pytorch, lowcode ni database-migration — un job spark `gpu` tire dès aujourd'hui `spark-py:3.5.9-gpu`, que rien ne publie (ImagePullBackOff) | backend : refuser `gpu` (501 `feature_disabled`) pour tout type sans image `-gpu` publiée ; puis, si la redistribution NVIDIA est validée, clés `pytorch-gpu` (types `pytorch`, `xgboost`) et `tensorflow-gpu` (type `tensorflow`) dans la table, lues à la place du suffixe (ADR 0016, mise à jour du 2026-09-28) |
| §3.10, 3.11, 3.13 | dans les images de la famille Python, `site-packages` appartient à root (contrairement à `python`) | un `pip install` au run doit passer par `--target /workspace/lib` + `PYTHONPATH`, ou un `PYTHONUSERBASE` sous `/workspace` |
| §4.3 | MLflow journalise `torch==2.13.0` sans le suffixe `+cpu` | un modèle torch servi réinstallerait la roue CUDA : passer `pip_requirements` explicitement |
| §3.1 | sous `readOnlyRootFilesystem`, `pip3 install` nu échoue dans `python` | le run.sh doit utiliser `pip3 install --user --no-index --find-links /workspace/files` |
| §3.22 | FlinkRunner Python en harnais PROCESS : sans stockage partagé, le taskmanager ne trouve pas les artefacts rangés par le serveur de jobs du pilote dans SON `/tmp` | le pilote doit passer `--flink_submit_uber_jar` (ou un `--artifacts_dir` partagé) ; le taskmanager doit avoir un répertoire courant inscriptible (image : `WORKDIR /tmp`) |
| §3.14 | KNIME ≥ 5.9 n'a plus d'exécution batch (« KNIME Batch Executor is not installed », code 5) | image en 5.8.4, figée (décision de Vincent) ; le type ne pourra plus suivre les versions de KNIME |
| §3.15 | la CLI Liquibase appelée par `LiquibaseCommandLine` ignore `--classpath` | lanceur par `LiquibaseLauncher` (fait dans l'image) ; la fiche peut garder `classpath:` dans le `--defaults-file` |
| §4.2 | Superset 6.1 ignore `AUTH_REMOTE_USER` tant que sa vue de connexion SPA est montée | `CUSTOM_SECURITY_MANAGER` (fait dans l'image) ; `guard` doit poser `X-Graal-User` sur `/login/` au premier accès |
| §4.2 | Zeppelin : serveurs Thrift et passerelle py4j hors boucle locale, sans option pour l'empêcher | corrigé dans l'image (`LD_PRELOAD` bind-loopback + deux réglages) ; rien à faire dans `deploy/` |
| §3.10, 3.11, 3.13 (GPU) | TensorFlow puis triton dans un même processus : SIGSEGV | deux images, `pytorch-gpu` et `tensorflow-gpu` ; un job GPU ne peut plus mêler TF et torch ; résolveur : clé `<nom>-gpu` par type (ADR 0016, mise à jour) |

## Reconstruire et tester

Rejoué en entier le 2026-09-28, deux fois (10:15–11:10 puis 19:33–19:55, les 34 dossiers ;
ordre ci-dessous non suivi, jusqu'à cinq builds en parallèle ; `rt.sh` local, même boucle). Deux pièges du journal : un smoke qui fait `tee /dev/stderr` (flink-beam)
TRONQUE le fichier si stderr y est redirigé directement — passer par `2>&1 | cat > journal` ;
et les archives Apache viennent de `dlcdn.apache.org` (hadoop, zeppelin).

Depuis la racine du dépôt, une fois Docker Desktop revenu (`docker info --format
'{{.ServerVersion}}'` affiche une version). Si un build échoue sur « error getting
credentials » (aide d'identification `desktop.exe` sous WSL) :
`export DOCKER_CONFIG=$(mktemp -d) && echo '{}' > $DOCKER_CONFIG/config.json && ln -s ~/.docker/cli-plugins $DOCKER_CONFIG/cli-plugins`
(pulls anonymes, la configuration de l'utilisateur n'est pas touchée).

L'ORDRE compte : le smoke de `flink-beam` utilise les images `flink` et `beam-python`,
celui de `jvm-builder` utilise `flink`, ceux de `toolbox` et `lowcode` lancent
`python:3.11-slim-bookworm` comme faux graal-api, celui de `unit-guard` exige `openssl`
et `python3` sur l'hôte. La boucle commence par les huit images que la revue exige en
premier (spark-py, unit-guard, kafka, rstudio, flink, airflow, python-ml, mlserver), puis
les modifiées depuis la panne (python, jupyter, code-server), puis le reste ; chaque
build et chaque smoke laissent leur journal dans `/tmp/graal-rt-<nom>.log`.

```
for x in spark-py:3.5.9 unit-guard:1.39.1 kafka:4.3.1 rstudio:4.6.1 flink:1.20.5 \
         airflow:3.3.2 python-ml:2026-09-28 mlserver:1.7.1 \
         python:3.11 jupyter:2026-09-21 code-server:4.141.0 \
         toolbox:3.21 lowcode:3.21 jvm:21 hadoop:3.4.3 liquibase:4.33.0 beam-java:2.76.0 \
         beam-python:2.76.0 flink-beam:1.20.5-beam2.76.0 jvm-builder:17 knime:5.8.4 \
         dask:2026.8.0 ray:2.58.0 pytorch-gpu:2026-09-28 tensorflow-gpu:2026-09-28 mxnet:1.9.1 dbt:1.11.15 \
         pulsar:4.0.14 tfserving:2.20.0 torchserve:0.12.0 superset:6.1.0 \
         metabase:0.63.18.2 grafana:13.2.2 zeppelin:0.12.1; do
  n=${x%%:*}
  { docker build -t graal-rt-test/$x runtime-images/$n/ \
      && runtime-images/$n/smoke.sh graal-rt-test/$x; } >/tmp/graal-rt-$n.log 2>&1 \
    && echo "SMOKE OK $n" || echo "ECHEC $n (journal : /tmp/graal-rt-$n.log)"
done
docker images 'graal-rt-test/*' --format '{{.Repository}}:{{.Tag}} {{.Size}}'
```

`pytorch-gpu` et `tensorflow-gpu` se construisent et se testent localement ; la CI les publie
dans le projet privé `graal-runtime-gpu` (2026-10-23).

Passe GPU réelle (seconde carte ; sous WSL, les deux GPU restent visibles) :
`SMOKE_GPU=device=1 runtime-images/pytorch-gpu/smoke.sh graal-rt-test/pytorch-gpu:2026-09-28` et
`SMOKE_GPU=device=1 runtime-images/tensorflow-gpu/smoke.sh graal-rt-test/tensorflow-gpu:2026-09-28`.
Si un `diff` apparaît sur `lib.sha256` ou `repo.sha256`, ou si `sha256sum -c` échoue sur
`plugins.sha256` au build, un fichier de Maven Central a changé : le signaler, ne pas
régénérer le verrou à l'aveugle.

Régénérer `plugins.sha256` (seulement si la version de `maven-dependency-plugin` change,
dans les DEUX `pom.xml`) : dans un dossier vide, un `pom.xml` sans dépendance qui ne déclare
que ce plugin, puis, sous JDK 17 et Maven 3.9.16,
`mvn -B -q --strict-checksums -Dmaven.repo.local=$PWD/r org.apache.maven.plugins:maven-dependency-plugin:<v>:copy-dependencies`
et `cd r && find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | sort -z | xargs -0 sha256sum | sed 's#  \./#  #'`
(aucun `maven-metadata*.xml` ne doit apparaître : il trahirait une plage de versions).
Vérifier le jar du plugin (sha1 de Central, signature PGP contre
`https://downloads.apache.org/maven/KEYS`) et copier la liste dans `liquibase/` ET
`beam-java/`.

## Publication par la CI

Un Trigger par dossier publié, tous sur le même modèle,
même TriggerTemplate et même Pipeline pour les 32 : ils ne diffèrent que par
`CONTEXT_BUILD`, `IMAGE`, `PIPELINE_NAME` (= dossier = dépôt Harbor, relu par le rapport
Trivy) et `CACHE_REPO`. Clone clairsemé du seul dossier : chaque `COPY` doit rester dans
le dossier de l'image (vérifié pour les 34 dossiers). **36 dossiers, 36 Triggers** :
`pytorch-gpu` et `tensorflow-gpu` ont les leurs, vers le projet PRIVÉ `graal-runtime-gpu` (licences NVIDIA, voir « Licences à connaître »). Kaniko v1.23.2, `--registry-map` vers les
proxies Harbor ; les sept `COPY --chmod=0755` visent des scripts déjà exécutables dans
le dépôt (mode 755 conservé par un `COPY` simple) : rien ne dépend de la prise en
charge du drapeau par Kaniko, non éprouvée ici.

À savoir avant le premier push de `main` qui touche ce dossier :
- **32 Triggers partent ensemble** à la fusion de cette branche — tous : les 27 dossiers
  ajoutés qui en ont un, plus python, spark-py, toolbox, jupyter et code-server, modifiés, alors que le quota du
  namespace de la CI (`requests.memory: 16Gi`, 4 Gi par Kaniko) n'en laisse passer
  qu'environ **quatre à la fois**. Les autres attendent (`ExceededResourceQuota`), mais
  le délai de 2 h du PipelineRun court pendant l'attente : les derniers échoueront en
  délai dépassé et seront à relancer ;
- les plus lourdes (`jvm-builder`, `flink-beam`, `knime`) approchent la limite de 8 Gi
  de mémoire du pas Kaniko et le stockage éphémère du nœud : non éprouvé ;
- `pytorch-gpu` et `tensorflow-gpu` (≈ 8 GB chacune) partent vers le projet PRIVÉ
  `graal-runtime-gpu`, jamais vers le projet public.

## Contrat imposé par le scheduler (lecture des templates FreeMarker legacy)

Source : l'ancien monorepo, `platform/application/api/system/extensions/
kubernetes-scheduler/src/main/{resources/templates,java}` (chemin corrigé le
2026-09-24 : le legacy est monté sur ce poste à l'ancien monorepo, pas
`/home/devil/git/team` — LECTURE SEULE, aucun changement dedans)
(`KubernetesJobSchedulerAdapter.java`, `KubernetesWorkspaceSchedulerAdapter.java`,
tous deux présents et vérifiés), lecture seule. Résumé pour l'agent backend qui
réécrira ces templates :

**Job Python** — pod `batch/v1 Job`, conteneur `${key}-driver`, args
`["/bin/run.sh"]` (le run.sh est monté via configMap, en 0755, sur `/bin/run.sh`).
Le run.sh fait `pip3 install /workspace/*.whl|*.tar.gz` ou
`pip3 install -r /workspace/requirements.txt` puis
`python3 -m ${module}` / `python3 /workspace/${file}`. Montages clés :
`workspace-volume` (emptyDir) → `/workspace` (code + libs, rempli par un
init-container `prepare-s3` qui fait `aws s3 cp` avec des credentials **tenant**,
pas d'appel à graal-api) ; `tmp-volume` (emptyDir) → `/tmp` ;
`kubeconfig-volume` → `/custom/kube`. Env (vérifié ligne à ligne dans `job.yaml.ftl`
l.541-585) : `GRAAL_TENANT`, `GRAAL_BRIDGE`, `GRAAL_PROJECT`, `GRAAL_JOB`,
`GRAAL_RUN`, `SERVICE_ACCOUNT_NAME=${job.id}-sa`, `HADOOP_CONF_DIR=/etc/hadoop/conf`,
`HADOOP_TOKEN_FILE_LOCATION=/hadoop/tokens-file`,
`KUBECONFIG=/custom/kube/config`, + `job.options.env` utilisateur. Montage
supplémentaire non listé précédemment : `run-command-volume` → `/bin/run.sh`
(readOnly, 0755) et `tokens-hive-volume` → `/hadoop/tokens-file` (readOnly).

**Job Spark** — même contrat que Python, + `SPARK_HOME=/opt/spark`,
`run.sh` appelle `/opt/spark/bin/spark-submit`. **Contradiction avec le plan P3** :
le legacy soumet en `--master k8s://...` (mode cluster, le driver crée les
executors) ; le plan veut du LOCAL mode en un seul pod → le `run.sh`/submit command
généré doit changer côté backend (`--master local[*]`, suppression de
`spark.kubernetes.*`, plus besoin du `${job.id}-sa` + RoleBinding `edit` pour
créer des pods executor). Rien à faire ici côté image, tout est signalé à l'agent
backend.

**Low-code** — **pas un runtime dédié** : un init-container
(`graalsystems/lowcode:1.0.0-release-6`, à faire disparaître) qui appelle
`POST {api-endpoint}/api/v1/code?download&source=etl&destination=${mode}`
(`mode` ∈ pyspark/pandas/flink/ray/apache_beam/dask), dézippe dans `/workspace`,
puis le job continue avec l'image runtime normale (python/spark/...) selon `mode`.
Mécanisme vérifié à la source (`KubernetesJobSchedulerAdapter.java`, méthode
`preLowCode` l.1703-1820, appelée l.1301) : un job de type `LowCodeOptions` est
transformé en job du type cible (`SparkOptions` pour pyspark/apache_beam,
`PythonOptions` pour pandas, `FlinkOptions`, `RayOptions`, `DaskOptions`) avec une
`VirtualLibrary` nommée `src/code.py` (ou `target/flink.jar`/`beam.jar`) et un
metadata `lowcode=true` + `definition` (le DAG JSON sérialisé) + `mode` posé sur ce
nouveau job. C'est ce metadata `lowcode` qui déclenche l'inclusion conditionnelle de
`low-code.yaml.ftl` dans `initContainers` (`job.yaml.ftl` l.413 et l.579, deux
points de rendu — driver + template pod-level probablement, à confirmer côté
backend). Les images docker legacy figées en dur dans `preLowCode`
(`graalsystems/spark:python-3.3.1-release-2`, `graalsystems/python:3.9-release-2`,
toutes deux marquées `// TODO` dans le code source) sont celles que
`runtime-images/python` et `runtime-images/spark-py` remplacent. Voir
[`lowcode/IMPORT.md`](../lowcode/IMPORT.md) (moteur low-code, racine du dépôt) pour la suite (3 conventions d'appel différentes trouvées
pour "comment graal appelle lowcode", à vérifier avant le proxy J2).

**Workspace Jupyter** — `apps/v1 Deployment`, pas de command/args (image only),
mount `workspace-conf` → `/home/jovyan/.jupyter/jupyter_notebook_config.py`
(password/token vides — l'accès passe par le sidecar `oauth2-proxy` devant).

**Workspace VS Code** — `Deployment`, args
`["/home/coder/projects/", "--auth", "none"]`, `PORT=8080`, mount
`workspace-volume` (emptyDir) → `/home/coder/projects/`.

**Toutes les images actuelles sont sur `docker.io/graalsystems/*` ou
`docker.io/graalsystems`-adjacentes** (vouées à suppression, cf.
`docs/plan-relance.md`) — remplacées ici par
`registry.example.com/graal-runtime/<name>:<tag>`.

## Écarts trouvés (pour l'agent backend / scheduler, rien corrigé ici)

1. **Aucun `securityContext` sur les pods de job** (ni `runAsNonRoot`, ni capacités
   dropées, ni `readOnlyRootFilesystem`). Seul le pod spark driver/executor
   *legacy* (mode cluster, à supprimer avec P3) a `fsGroup: 2000`. Les images de ce
   dossier tournent non-root par défaut *elles-mêmes*, mais sans `fsGroup` côté pod,
   les `emptyDir` montés (`/workspace`, `/home/coder/projects/`, etc.) seront créés
   avec l'ownership par défaut de Kubernetes (souvent root) — à corriger dans les
   nouveaux templates (macro securityContext mentionnée au plan §5).
2. **`ServiceAccount` + `RoleBinding→ClusterRole edit` créés par job/workspace** —
   anti-pattern déjà identifié au plan (P3/S6), confirmé en lisant le code : à
   remplacer par le SA plateforme unique `graal-runner`.
3. **`sudo chown -R coder:coder /home/coder/` dans l'initContainer vscode legacy** —
   incompatible PSA restricted. Réglé côté image ici (ownership correcte au build),
   mais l'initContainer lui-même doit disparaître des nouveaux templates.
4. **Port `jupyter` probablement faux** dans le Deployment workspace (`8080`
   déclaré vs `oauth2-proxy` qui route vers `8888`) — voir section jupyter
   ci-dessus.
5. **3 conventions différentes trouvées pour l'appel graal → lowcode**
   (`/code?verify&...` côté `RemoteCodeVerifierAdapterImpl.java`,
   `/api/v1/code?download&...` côté scheduler, `/tasks/actions` côté router
   FastAPI réel) — détail complet dans [`lowcode/IMPORT.md`](../lowcode/IMPORT.md) (moteur low-code, racine du dépôt).

## Non vérifié / limites connues

- **Les 34 images reconstruites et SMOKE OK le 2026-09-28 (19:33–19:55)**. Passe GPU
  réelle : tensorflow-gpu OK, pytorch-gpu OK (torch sur sm_120, convolution cuDNN, `torch.compile` par triton, xgboost `device=cuda`). Elle n'a tourné que sur une RTX 5060 Ti
  (sm_120) sous WSL ; pas sur la RTX PRO 2000 de la cible, ni en multi-GPU, ni sous le GPU
  Operator d'un cluster.
- **Épinglage apt/apk** : les dépôts Alpine, Debian et Ubuntu ne gardent que la dernière
  révision d'un paquet. Chaque build cassera, franchement, à la prochaine mise à jour de
  sécurité de l'OS (par exemple `curl=8.5.0-2ubuntu10.15`, épinglé par neuf images sur
  Ubuntu 24.04), jusqu'à ce qu'on réépingle. C'est voulu (échec franc plutôt que dérive),
  mais cela touche les 30 images qui épinglent un paquet de l'OS.
  Arrivé le 2026-10-15 (Debian 13 `+deb13u7`, Ubuntu `ubuntu10.16`) : voir « Remise au vert du
  2026-10-15 ».
- **pip** : `python`, `spark-py`, `mlserver` et `torchserve` installent désormais par un
  verrou à empreintes comme les familles Python et Beam (second passage du 2026-09-28) ;
  images reconstruites et smokes passés le 2026-09-28. `python-ml` résout
  encore sur deux index en `unsafe-best-match` : sans risque au build (`--require-hashes`
  refuse tout fichier inconnu, quel que soit l'index), mais la sélection de version, à la
  régénération du verrou, peut prendre un paquet sur l'un ou l'autre index.
- Pas d'aller-retour vers un vrai S3 ni vers la façade REST Iceberg (L-I1), pas de
  lecture par Trino d'une table écrite par ces images, pas de JWKS réelle de graal-api
  pour `guard` (ni son relais WebSocket), pas de vraie façade MLflow (L-I2).
- Aucune image n'a été admise par un **vrai** contrôleur PSA restricted (Kyverno, k3d) :
  seulement simulé (`--cap-drop=ALL --security-opt=no-new-privileges`, seccomp par
  défaut de Docker).
- Rien n'est poussé sur `registry.example.com` : le projet `graal-runtime` n'existe
  pas encore (geste D4) ; digests locaux seulement.
- TensorFlow 2.21 sur sm_120 : fonctionne par compilation JIT du PTX (la roue s'arrête à `compute_90`) ; performances non mesurées. Le JRE 17.0.5 embarqué par KNIME 5.8.4 n'a pas été audité (CVE).
- La JWKS de `guard` est lue en HTTP clair sur `graal-api:8080`, comme le prévoit la
  conception : sa confiance repose sur le réseau interne au cluster (NetworkPolicy).
