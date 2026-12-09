# ADR 0052 — Les programmes SAS s'exécutent sans licence SAS, par graal-sas (Python, pandas, DuckDB)

**Date** : 2026-10-10 · **Statut** : acceptée (lot L12 du programme « graal complet ») ·
**Remplace** : la cible « interpréteur Beam en Java 21 » du dossier `docs/design/port-sas.md` §3
(proposition du 27/09, jamais engagée) · **Liens** : [ADR 0016](0016-resolution-des-images-de-runtime.md),
[ADR 0018](0018-graal-orchestre-ses-runs-sans-crd.md), [ADR 0025](0025-un-secret-par-run-possede-par-son-job.md),
[ADR 0029](0029-facade-rest-iceberg-dans-graal-api.md), [ADR 0030](0030-chaine-d-approvisionnement-sbom-scan-bloquant-signature-digest.md).

## Contexte

Le type de job `sas` existait au contrat (`SASOptions.lines`) sans rien pour l'exécuter : l'init-container
`sas-code` appelait `/api/v1/code?source=sas&destination=beam` (adaptateur absent depuis l'import), compilait le
résultat par `javac` dans le pod, « réparait » un échec en ajoutant une accolade, tirait une image Docker Hub
non publique et root, et `sas.run.sh` avalait le code retour de la JVM. Le dossier `port-sas.md` a mesuré le
transpileur legacy (`team:…/sas-lang`, `sas-interpreter`) : **2 sondes conformes sur 35, 0 programme public
sur 51**, une grammaire dont la moitié des lignes vient d'un dépôt sans licence. Il n'y avait rien à porter au
sens d'un déplacement de code ; il restait une idée (SAS sans licence SAS) et une liste de constructions.

Le brief du 10/10 demande un type `sas` qui exécute DATA step, PROC SQL/SORT/MEANS/FREQ/PRINT, macros simples,
LIBNAME vers Iceberg/S3/JDBC et la lecture `.sas7bdat`, **sans licence SAS**, par un interpréteur vers
Python/pandas ou Spark SQL, et seulement si aucun moteur compatible open source sérieux n'existe.

## Évaluation des moteurs existants (2026-10-10)

| Candidat | Nature | Licence | Verdict |
|---|---|---|---|
| Altair SLC (ex-WPS) | Compilateur du langage SAS, complet | **Propriétaire** (licence par cœur) | Écarté : c'est une licence, pas « sans licence » |
| SAS 9.4 / Viya, SAS OnDemand | Le produit | Propriétaire ; OnDemand interdit l'usage hors formation | Écarté |
| SASPy, `sas_kernel` | Pilotent un serveur SAS | Apache-2.0, mais exigent une installation SAS sous licence | Écarté |
| Carolina (Dulles Research), SPROCKET, SAS2PY | Convertisseurs SAS → Java/Python | Propriétaires ou services | Écarté |
| `xueqilsj/sas-grammar` (origine de la grammaire legacy) | Grammaire ANTLR partielle | **Aucune licence** (API GitHub `license: null`) | Écarté (`port-sas.md` §6) |
| Transpileur legacy (`team`) | Visiteur ANTLR → Java Beam | Interne, grammaire dérivée sans licence | Écarté : 2/35 sondes, 0/51 programmes |
| pandas `read_sas`, `pyreadstat`, `parso` | Lecteurs de `.sas7bdat` / XPORT | BSD-3 / Apache-2.0 | **Retenu pour la lecture** (`pandas.read_sas`, aucune dépendance de plus) |

Aucun moteur open source sérieux n'exécute le langage SAS (recherche du 2026-10-10 : seuls des produits
commerciaux, WPS/Altair SLC, ou des outils qui exigent SAS). D'où la décision.

## Décision

1. **graal-sas, un interpréteur écrit pour graal**, en Python 3.11, dans `runtime-images/sas/graal_sas/`
   (≈ 9 000 lignes) : préprocesseur macro, lexer et parseur des instructions écrits à la main (**aucune
   grammaire reprise** du legacy ni d'un tiers), étape DATA compilée en fermetures Python sur un PDV, PROC sur
   pandas, PROC SQL traduit vers **DuckDB** (MIT) via **sqlglot** (MIT). Pas de génération de code, pas d'`eval`,
   pas de JVM. Le choix du dossier du 27/09 (Beam, Java 21, 177 à 272 jours) est remplacé : Python/pandas est
   l'une des deux cibles que le brief autorise, il réutilise l'image `python` de graal (même socle et mêmes
   versions de pandas, pyarrow, pyiceberg, s3fs), et un pod suffit (D1 : tous les types en mode local).
2. **Zéro faux vert** (critère K1 du dossier) : une construction reconnue mais hors de la liste publiée lève
   `ERROR: <construction> n'est pas prise en charge par graal-sas (voir la liste publiée)` et le programme sort en
   **code 3** ; une ERROR du programme en **code 2** ; une exception non traduite en **code 1** (panne du moteur,
   jamais présentée comme un succès). Après une ERROR, les étapes suivantes ne s'exécutent pas (comme le mode
   « vérification de syntaxe » de SAS en lot). Le journal a la forme d'un journal SAS (`NOTE:`, `WARNING:`,
   `ERROR:`), en français, sans texte copié de SAS ; sa première ligne dit que SAS est une marque de SAS Institute.
3. **Exécution dans graal** (ADR 0018, PSA restricted, sans CRD) : le programme part dans la ConfigMap du run
   (`program.sas`, chaîne YAML échappée, monté en lecture seule sur `/etc/graal-sas/program.sas`) ; `sas.run.sh`
   finit par `graal-sas run …`, dernière commande sous `errexit`, donc son code est celui du conteneur ; le Job
   porte une **`podFailurePolicy`** `FailJob` sur les codes 2 et 3 (un programme faux ne se relance pas, même
   avec `max_retries` > 0). L'init-container `sas-code` est retiré, avec son appel à `/api/v1/code`, son `javac`
   et son image Docker Hub. Rootfs en lecture seule. Le résumé du run (`GRAAL_RUN_RESULTS`, ERROR, WARNING,
   tables WORK) est la dernière ligne du journal, rangée par graal dans `run.metadata.results`.
4. **Bibliothèques** (`LIBNAME`) : WORK en mémoire ; répertoire (lecture `.sas7bdat` / `.xpt` / Parquet,
   écriture Parquet avec les attributs SAS dans les métadonnées du schéma) ; `S3` (s3fs) ; `ICEBERG` par la
   façade REST de graal-api et le jeton de run (ADR 0029 : aucune clé S3, signature déportée) ; `POSTGRES` et
   `JDBC` (URL `jdbc:postgresql://` seulement, pilote psycopg2). **Un identifiant ne s'écrit jamais en clair** :
   `password=` et `secretkey=` n'acceptent que `"${secret:<nom>}"`, résolu dans `unseal.properties` (les secrets
   du job, ADR 0025) ; un littéral est une ERROR (le legacy recopiait le mot de passe dans le Java généré).
   Oracle, SQL Server, ODBC, Teradata, Hadoop, CAS, XLSX : hors liste (code 3).
5. **Image** `runtime-images/sas` (uid 10001, tini, verrou pip à empreintes, même correctif pyiceberg que
   `python`) ; le **banc de conformité est rejoué au build** : une image dont le corpus n'est pas vert ne se
   construit pas. Clé `graal.runtime.images.sas` (`GRAAL_RUNTIME_IMAGE_SAS`), chart `api.runtimeImages.sas`.
6. **Couverture mesurée**, pas déclarée :
   - corpus graal (`runtime-images/sas/corpus/`, 115 programmes au 2026-10-10) : chaque programme porte ses
     sorties attendues, calculées à la main d'après la sémantique documentée de SAS, et le code de sortie
     attendu ; 30 programmes « hors liste » vérifient le code 3, 12 programmes d'erreur le code 2 ;
   - corpus public de SAS Institute (`sassoftware/sas-code-examples`, Apache-2.0, 51 programmes), non recopié :
     `bench/corpus_public.py` les exécute avec des tables SASHELP **de substitution** (schéma publié, valeurs
     générées : les tables de SAS ne sont pas redistribuables) et publie la répartition des codes de sortie.
   La liste publiée est `runtime-images/sas/COUVERTURE.md`.
7. **Ce que graal-sas n'est pas** : un clone de SAS. Les procédures statistiques (REG, LOGISTIC, GLM, MIXED,
   SURVEY*, UNIVARIATE…), graphiques (SG*), REPORT, TABULATE, FCMP, PICTURE, les objets HASH, MODIFY/UPDATE,
   LINK/GOTO, `%GOTO`, ODS autre que la destination listing, sont hors liste et le disent (code 3). Les nombres
   aléatoires (RAND, RANUNI) ne reproduisent pas la suite de SAS.

## Conséquences

- Le type `sas` cesse d'être un 501 de fait (image absente) et un faux départ (init `sas-code`) : il tourne
  par défaut, dès que l'image `graal-runtime/sas` est publiée par la CI (Trigger par dossier de
  `runtime-images/`). Tant que le SHA n'est pas publié, la valeur par défaut est le tag lisible `sas:1.0.0`,
  à remplacer par `sas:<SHA>@sha256:…` dans `deploy/graal/values*.yaml` (geste de l'orchestrateur après fusion).
- La seed `sas2.44.0` est désactivée au profit de `sas1.0.0` ; le job d'exemple `examples-sas-1` perd son
  `docker_image` Docker Hub (changelog `job-updates-l12-sas`).
- `POST /code?source=sas` reste refusé (`LANGUAGE_CONFIGURATION_ERROR`) : graal-api ne transpile plus rien.
- Maintenir la liste publiée = ajouter un programme au corpus **avant** d'ajouter la construction à
  `COUVERTURE.md`. Une régression du moteur fait échouer le build de l'image.

## Ce qui ferait changer d'avis

- Un client dont le corpus réel (critère K4 du dossier, ≥ 70 % de sorties égales, mesuré avec sa licence SAS)
  reste sous le seuil pour des raisons de volume : PROC SQL est déjà sur DuckDB, l'étape DATA passerait alors
  sur un moteur colonne (DuckDB ou Spark SQL) pour les étapes sans état ligne à ligne.
- Un moteur SAS-compatible publié sous une licence ouverte (Apache-2.0, MIT, BSD, MPL, EPL) et maintenu.

## Mise à jour du 2026-10-19 — projets réels, rapports, paramètres

Le §7 disait « hors liste » des constructions qu'emploient les projets réels. Elles sont désormais dans la liste
publiée, chacune avec ses programmes du corpus (131/131) :

- **Projets multi-fichiers** : une archive zip (extraction protégée) ou un dépôt git https (dulwich, sans
  binaire git) devient la racine du run ; programme principal par son chemin ; macros d'autocall
  (`SASAUTOS`, `MAUTOSOURCE`) ; `%INCLUDE` relatifs au projet.
- **Références et imports** : `PROC IMPORT/EXPORT DBMS=XLSX` (openpyxl, MIT), `PROC FORMAT CNTLIN=`.
- **Paramètres** : variables d'environnement du job (`%SYSGET`, `SYSGET()`, `ENVLEN()`).
- **Rapports** : ODS HTML (graphiques SVG), ODS EXCEL, ODS CSV ; `PROC REPORT`, `PROC TABULATE`, `PROC SGPLOT`
  (sous-ensembles publiés, le reste en code 3). PDF, RTF et PowerPoint restent hors liste.
- **Sorties** : tout ce que le programme écrit dans le répertoire de sortie est publié à la fin du run sous
  `s3://<bucket du projet>/<préfixe>/<job>/<run>` (identifiants du Secret du run, règles du low-code) et listé
  dans `run.metadata.results.outputs`.

Preuves hors graal : le programme du CDC inchangé sur NHANES (`dev/demo-data/sas-nhanes`) et le projet « bilan
électrique régional » (`dev/demo-data/sas-energie`, 62 étapes sur les données ODRÉ 2024, 0 ERROR). Le §7
(statistiques, `MODIFY`, `HASH`, `PICTURE`, ODS PDF) reste valable pour ce qui n'est pas cité ici.
