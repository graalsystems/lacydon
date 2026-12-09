# ADR 0072 — Lignage OpenLineage, contrôles qualité et aperçu par étape : des lignes du journal du run, relues à la fin du Job

**Date** : 2026-10-10 · **Statut** : proposée (lot L07) · **Portée** : moteur `lowcode/`
(`graal_runtime.py`, tâches `expect` et `preview`), `backend/app` (`RunArtifacts`, `RunEventWatcher`,
`EventManager`, `LineageManager`, `LowCodePreviewManager`, `MetaBridges`), console, MCP

## Contexte

F5.5 (lignage colonne), F2.5 (contrôles qualité intégrés), F2.4 (aperçu par étape) et F5.3 (catalogue
synchronisé) demandent que graal apprenne, à la fin d'un run, ce que le run a lu, écrit, vérifié ou
montré. Or le conteneur d'un run n'a **aucun jeton** vers graal-api (ADR 0025, règle 9) ; un sidecar
OpenLineage par pod (legacy, Pulsar) ou un Marquez ajouteraient un service et un droit d'écriture.

## Décision

1. **Le run imprime, la plateforme relit.** Le code low-code généré imprime à sa sortie (atexit, succès
   ou échec) au plus une ligne par artefact : `GRAAL_OPENLINEAGE <RunEvent OpenLineage 2-0-2>` (facettes
   `schema` et `columnLineage`), `GRAAL_QUALITY_REPORT <rapport>`, `GRAAL_PREVIEW <aperçu>`.
   `RunEventWatcher` relit la fin du journal du conteneur principal UNE fois (`pods/log`, déjà accordé ;
   2 000 lignes, 1 Mio par objet, 20 événements) avec `GRAAL_RUN_RESULTS`, et l'événement de fin les
   remet au domaine (retirés des métadonnées de l'événement).
2. **Faits déclarés, identité de plateforme** : l'identité du run, du job et du projet vient de graal,
   jamais de l'événement (un `run.runId` ou un `job.namespace` usurpés sont ignorés) ; tout est rangé
   dans le locataire du run.
3. **Lignage stocké et servi par graal** (`s_system.lineage_*`) : événement brut, arêtes run → jeux,
   schémas, lignage colonne ; un run rejoué remplace sa projection. Lecture : `/catalog/read` pour un
   jeu et son graphe, droit de lire le run pour ses événements. Pas de Marquez.
4. **Qualité** : tâche `expect` (non nul, unicité, plage, regex, nombre de lignes, fraîcheur, ensemble),
   sévérité `error` (fait échouer le run, après le rapport) ou `warning` ; le statut est posé sur les
   jeux ÉCRITS par le run (badge du catalogue).
5. **Catalogue** : en fin de run, chaque jeu écrit entre dans la couche `lineage`, et les tables Iceberg
   du locataire dans la couche `iceberg` (catalogue JDBC de l'ADR 0020, §4) ; `GET /tables?search=`
   cherche dans le catalogue (PostgreSQL), filtré par la lecture de chaque couche.
6. **Aperçu par étape sur un run éphémère** (`POST /jobs/{jobId}/previews`) : le DAG réduit à l'étape et
   ses ancêtres plus une tâche `preview`, lancé par le chemin ordinaire d'un run (droits, quotas,
   secrets, egress, figement) avec une définition posée en contexte Reactor — le job stocké ne change
   pas. Les `/sessions` Zeppelin restent en 501 (motif inchangé).

## Conséquences

- Un run qui ne passe pas par le moteur low-code (python, spark écrits à la main) peut imprimer les
  mêmes lignes ; l'auditeur OpenLineage de Spark (transport console) reste à brancher.
  **Mise à jour du 2026-11-01 (ADR 0105, lot H9)** : branché, en transport **`file`** et non `console` — le journal
  de Spark mélange ses lignes, et `RunArtifacts` ne relit que les 2 000 dernières. L'écouteur
  (`openlineage-spark_2.12` 1.54.0 dans l'image `spark-py`) écrit dans `/tmp/graal-lineage/events.jsonl` (emptyDir) ;
  à la fin du run, `lineage.spark.sh.ftl` réimprime en `GRAAL_OPENLINEAGE` les événements `COMPLETE`/`FAIL` qui
  portent des jeux, 20 au plus, de moins de 1 Mio chacun (builtins de bash seulement). Posé pour `spark` (local et
  distribué), `hive`, `apachesqoop`, `compare` et `iceberg-migration` ; **pas** pour le low-code `pyspark`/`java`, qui
  émet déjà son événement (deux nommages créeraient des nœuds en double). `spark.openlineage.*` est réservé à la
  plateforme ; les `spark.extraListeners` de l'utilisateur sont fusionnés en un seul `--conf`. Image sans le jar :
  aucun écouteur posé. Ni route, ni jeton, ni egress.
- Un journal perdu (pod collecté avant la lecture) perd les artefacts du run, pas son état.
- Les volumes sont bornés ; un lignage plus gros que 1 Mio par événement est ignoré et journalisé.

## Ce qui ferait changer d'avis

Un besoin de lignage en continu (flux) ou d'un producteur externe à graal : un `POST /lineage`
compatible avec le transport HTTP d'OpenLineage, authentifié par un jeton d'application.
