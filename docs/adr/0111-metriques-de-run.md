# ADR 0111 — Les métriques d'un run : une ligne `GRAAL_RUN_METRICS`, une table `run_metric`, trois routes

**Date** : 2026-11-05 · **Statut** : proposée (retour de Vincent du 2026-11-05 : « certains jobs doivent remonter des
métriques ; dbt et dlt le font déjà ; trouve un moyen de les extraire systématiquement et de les rendre visibles »)
· **Complète** : [ADR 0083](0083-exploiter-un-pipeline-client-dans-graal-run.md) §4 (rapport de run),
ADR 0072 (même canal : une ligne du journal) · **Ne touche pas** : l'ordonnanceur hors des
gabarits dbt, sqoop et hdfs-copy, les workflows, `features/data`.

## Contexte

Un run produit déjà trois choses lisibles : ses **résultats** (`GRAAL_RUN_RESULTS`, JSON libre, ADR 0083), son
**rapport** (`GRAAL_RUN_REPORT`, étapes normalisées) et son **lignage** (`GRAAL_OPENLINEAGE`). Aucun ne se prête à une
courbe : des résultats libres ne se comparent pas d'un run à l'autre, et personne ne sait dire « la durée de ce job a
doublé depuis dix jours » ni « ce modèle dbt perd des lignes ». dbt (`run_results.json`) et dlt (`load_info`) savent déjà
compter ; leurs chiffres meurent avec le pod.

## Décision

1. **Un canal, le même que les autres** : une ligne du journal du conteneur principal,
   `GRAAL_RUN_METRICS {"metrics":[{"name","value","unit","dimensions"}]}`. Aucun jeton, aucune route d'ingestion, aucun
   réseau. Relue par `RunEventWatcher` (`RunArtifacts`), rangée par `EventManager` sur la branche gagnante de
   `transitionRun` (une fin de run, une écriture), retirée du journal conservé. Plusieurs lignes : les points
   s'ajoutent, le dernier d'un même (nom, dimensions) l'emporte.
2. **Bornes** (`RunMeasures`, tout point hors borne est écarté et compté, jamais fatal) : 64 Kio par ligne, 200 points
   par run, 4 dimensions par point, valeur de dimension 64 caractères, nom `^[a-z][a-z0-9_.]{0,63}$`, clé de dimension
   `^[a-z][a-z0-9_]{0,31}$`, valeur finie, unité dans une liste fermée (`count`, `rows`, `bytes`, `seconds`,
   `milliseconds`, `percent`, `ratio`, `core_hours`, `gib_hours`).
3. **La plateforme pose ses propres mesures**, noms réservés `run.*` (un nom déclaré qui commence par `run.` est
   ignoré) : `run.duration_seconds`, `run.queue_seconds`, `run.cpu_core_hours`, `run.memory_gib_hours` (ces deux
   dernières à partir de l'usage d'instance, comme la facturation). La durée est aussi rangée côté serveur dans
   `metadata.duration_seconds` : elle n'est plus laissée au client.
4. **Stockage** : `s_system.run_metric (tenant_id, job_id, run_id, name, dims JSONB, value, unit, at)`, clé
   `(tenant_id, run_id, name, dims)`, index par (job, nom, date) ; 400 jours, purgés par `RunRetentionManager`.
5. **Contrat, trois routes en lecture, additives** (le mot `metrics` est pris par les métriques de ressources, d'où
   `measures`) : `GET /jobs/{id}/runs/{run_id}/measures`, `GET /jobs/{id}/measures` (noms connus), `GET
   /jobs/{id}/measures/{name}?from&to` (un point par run, 500 au plus, du plus ancien au plus récent ; unités additives
   sommées sur les dimensions d'un run, les autres moyennées). Droit : celui de lire le run.
6. **Émetteurs livrés** : dbt (`dbt.nodes{command,status}`, `dbt.elapsed_seconds`, `dbt.rows_affected`,
   `dbt.nodes_seconds`), sqoop (`sqoop.rows`), hdfs-copy (`hdfs.copy.{directories,files,bytes}`). dlt : depuis le
   2026-11-06, le type de job `dlt` ([ADR 0110](0110-type-de-job-dlt-tire-de-git.md) §7) émet `dlt.rows_loaded`,
   `dlt.table.rows_loaded{table}`, `dlt.tables`, `dlt.load_packages`, `dlt.failed_jobs`, `dlt.pipeline_runs`,
   `dlt.phase_seconds{phase}` ; un job `docker`/`python` qui emploie dlt imprime la ligne depuis `load_info`. Une image
   personnalisée émet la même ligne.
7. **Visibilité (console)** : détail d'un run, section « Métriques déclarées » (nom, dimensions, valeur, unité) ;
   détail d'un job, p50/p95 et taux d'échec (déjà servis par `/jobs/{id}/stats`) et courbe sur 30 jours d'une mesure
   choisie ; liste des runs, colonne épinglable sur une mesure.

## Conséquences

- Sans la ligne, rien ne change : un run qui n'émet rien n'a que les quatre mesures de la plateforme.
- Une mesure déclarée est **déclarée** : elle n'engage que le run (comme `GRAAL_RUN_RESULTS`) ; l'état vient du Job.
- Les runs passés n'ont que ce que la plateforme peut reconstruire : rien n'est rejoué.
- **Non vérifié** : k3d, dev, prod ; un job dlt réel.

## Ce qui ferait changer d'avis

- Un besoin de mesures à haute fréquence (plusieurs points par seconde) : il faudrait un magasin de séries, pas une ligne de journal.
- Un run qui doit émettre AVANT sa fin (alerte sur seuil en cours de run) : le canal du journal ne se lit qu'à la fin du Job.
