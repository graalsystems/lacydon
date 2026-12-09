# Low-code Engine :computer:
## Aim

The **no-code/low-code engine** creates code from a DAG (Directed Acyclic Graph). This executable code is generated in different programming languages.

Here is the list of all available languages:
* Python :snake:
    - Pandas :panda_face:
    - PySpark :sparkles:
    - Apache Beam :bulb:
    - Dask :desktop_computer:
* Java Spark :coffee:
* Flink :chipmunk:

## Useful commands

Outillage : [`uv`](https://docs.astral.sh/uv/) (plus de poetry). Python 3.13.

```bash
# installer les dépendances (crée .venv)
uv sync

# lancer le service en local (http://127.0.0.1:8000, doc sur /docs)
uv run python -m etl.run

# tests unitaires
uv run pytest tests/unit -q

# e2e des connecteurs (Docker, lot L07)
uv run --group e2e --group spark pytest tests/e2e_connecteurs -m connecteurs -v

# lint
uv run ruff check src tests

# un DAG -> une archive de code PySpark
./query.bash
```

### Avec Docker

```bash
docker compose up --build
# ou, sans compose :
docker build -t graal-lowcode:dev .
docker run --rm -p 8000:8000 --read-only --tmpfs /tmp \
  graal-lowcode:dev
```

L'image tourne en **uid 10001**, système de fichiers racine en lecture seule,
base épinglée par digest — elle passe PodSecurity `restricted` sans que le chart
ait à forcer quoi que ce soit.

### Tests e2e

Les tests e2e exécutent le code généré dans de vrais conteneurs (MinIO,
Postgres, Azurite, runtimes Spark/Flink/Beam). Ils demandent un démon Docker et
le groupe de dépendances `e2e` :

```bash
uv sync --group e2e
uv run pytest tests/e2e -vs
```

Ils **n'ont pas été rejoués** lors de la modernisation J2 (voir IMPORT.md).

## API routes


### TASKS

| Type   | URI                            | Params                                                                | Description                                                                       |
|--------|--------------------------------|-----------------------------------------------------------------------|-----------------------------------------------------------------------------------|
| POST   | /tasks/actions                  | `request`                             | Perform an action with a Dag either verify or code. |
| GET    | /tasks/actions                    |            | Get Dag actions.                            |
| POST    | /tasks/{task_id}/metadata | `task_id`<br/> `Dag` <br/>  | Infer schema.                  |
| POST   | /code                          | `language`<br/> `Dag`                                                 | **DEPRECATED** — remplacée par `POST /tasks/actions`. Aucun appelant interne ; suppression proposée dans `IMPORT.md`. |


> Les routes `marketplace` (`/templates`, `/renders`, `/github/*`) et `sessions`
> (Zeppelin) du legacy ont été **supprimées** au J2 : galerie de templates masquée
> et preview live hors du périmètre v1. Voir `IMPORT.md` et
> `docs/adr/0009-lowcode-service-sans-etat.md`.

### Health & métriques

| Type | URI | Description |
|---|---|---|
| GET | `/` | Page d'accueil |
| GET | `/health` | Liste des sondes |
| GET | `/health/liveness` | Sonde de vivacité |
| GET | `/health/readiness` | Sonde de disponibilité |
| GET | `/metrics` | Métriques Prometheus (préfixe `low_code`) |

## Contract

The low-code engine expects a JSON file as input. Examples of such files can be found in [`/tests/e2e/resources/dags`](https://gitlab.com/principal11/team/-/tree/master/platform/application/low-code/tests/e2e/resources/dags). Below is a mock example of such contract. It consists of two main elements, a DAG `id` and a list of `tasks`. Each task is made up of an `id`, a `type` and `params` (task parameters). All tasks except `read` are depended on other tasks, so there is an additional attribute `dependency`. This attribute is a list, it contains only one value for all tasks except `join` as we want to join at least two data frames.

```json
{
  "id": "dag1",
  "tasks": [
    {
      "id": "task1",
      "type": "read",
      "params": {
        "type": "file",
        "object": {
          "header": true,
          "type": "csv",
          "path": "data_input"
        },
        "connector": {
          "type": "local"
        },
        "structure": [
            {
                "name": "id",
                "type": "int"
            },
            {
                "name": "column1",
                "type": "int"
            },
            {
                "name": "column2",
                "type": "str"
            },
            {
                "name": "column3",
                "type": "str"
            },
            {
                "name": "column4",
                "type": "int64"
            },
            {
                "name": "column5",
                "type": "str"
            },
        ] 
      }
    },
    {
      "id": "task2",
      "type": "order",
      "dependency": ["task1"],
      "params": {
        "columns":[
          {
            "name": "column1",
            "direction": "asc"
          },
          {
            "name": "column2",
            "direction": "desc"
          }
        ]
      }
    },
    {
      "id": "task3",
      "type": "write",
      "dependency": ["task2"],
      "params": {
        "type": "file",
        "object": {
          "header": false,
          "type": "parquet",
          "path": "data_output"
        },
        "connector": {
          "type": "local"
        }
      }
    }
  ]
}


```
## Les tâches (32 types, 2026-10-27 ; lecture et écriture des magasins gérés le 2026-11-14)

Le discriminant `type` de chaque tâche choisit sa classe dans l'union discriminée
(`src/etl/dag/schemas/dag.py`). Les 12 types historiques sont dans `schemas/tasks.py` et
`schemas/params.py` ; les 14 types de préparation ajoutés le 2026-09-28 et les 4 du lot
« fonctions » (2026-10-27 : `deduplicate`, `regex`, `date_parse`, `bin`) ont leurs paramètres dans
`schemas/transforms.py`.

| `type` | Rôle | Entrées | Paramètres (`params`) | Schéma de sortie inféré |
|---|---|---|---|---|
| `read` | lecture fichier (CSV, Parquet), SQL, modèle, API REST, Iceberg, CDC, magasin géré (Neo4j, Qdrant, Milvus, OpenSearch) | 0 | `type`, `connector`, `object`, `structure` | `structure` |
| `write` | écriture fichier, SQL, modèle, Iceberg, magasin géré | 1 | idem | celui de l'entrée |
| `filter` | filtre (13 opérateurs, `and`/`or`/`not`) | 1 | l'arbre de conditions | inchangé |
| `order` | tri | 1 | `columns: [{name, direction}]` | inchangé |
| `join` | jointure `inner`, `left`, `right`, `outer` | 2 | `columns: [{left, right}]`, `join_type` | gauche + droite |
| `rename` | renommer une colonne | 1 | `old_name`, `new_name` | colonne renommée |
| `drop` | supprimer des colonnes | 1 | `columns` | sans elles |
| `distinct` | dédoublonnage | 1 | `columns` (facultatif : toutes) | inchangé |
| `aggregation` | `group by` + `count`/`sum`/`min`/`max`/`mean` | 1 | `group_columns`, `aggregations` | groupes + `<fonction>_<colonne>` |
| `print` | afficher les premières lignes | 1 | `number_of_lines` | inchangé |
| `train_model` | forêt aléatoire | 1 | `RandomForest` | inchangé |
| `predict_model` | prédiction | 2 | — | celui de la 2e entrée |
| `select` | sélection **et ordre** des colonnes | 1 | `columns` | ces colonnes |
| `union` | union PAR NOM de colonne (`UNION ALL`, ou `UNION` si `distinct`) | 2 à 16 | `distinct` | la 1re entrée (mêmes noms exigés) |
| `limit` | n premières lignes | 1 | `n` (0 à 10⁹) | inchangé |
| `sample` | échantillon de Bernoulli | 1 | `fraction` ∈ ]0, 1], `seed` | inchangé |
| `compute` | colonne calculée | 1 | `column`, `expression` (**arbre** : `column`, `literal`, `add`/`subtract`/`multiply`/`divide`, 64 nœuds au plus) | + la colonne (`double` pour une division) |
| `cast` | conversion de type, tolérante (illisible → null) | 1 | `columns: [{name, type}]`, types `int32`/`int64`/`str`/`bool`/`double`, et `vector` (Pandas, PySpark) | types convertis |
| `fill_null` | remplacer les nulls | 1 | `values: {colonne: valeur}` (du type de la colonne) | inchangé |
| `drop_null` | supprimer les lignes nulles | 1 | `columns`, `how` (`any`/`all`) | inchangé |
| `pivot` | pivot par agrégation conditionnelle | 1 | `index`, `pivot_column` (texte), `value_column`, `aggregation`, `pivot_values` (explicites, ≤ 100) | `index` + une colonne par valeur |
| `unpivot` | dépivot (*melt*) | 1 | `id_columns`, `value_columns` (même famille de type), `variable_column`, `value_column` | ids + nom + valeur |
| `window` | `row_number`, `rank`, `dense_rank`, `cumulative_sum` ; depuis le 2026-10-27 `lag`, `lead` (valeur `offset` lignes avant/après, défaut 1), `rolling_sum`, `rolling_mean` (cadre de `size` lignes jusqu'à la ligne courante, partiel en tête) | 1 | `function`, `partition_by`, `order_by`, `column` (cumul, décalage, glissante), `offset` (1 à 1 000), `size` (1 à 1 000), `output` | + `output` (`int32` ; numérique ; type de la colonne pour `lag`/`lead` ; `double` pour `rolling_mean`) |
| `explode` | éclater une liste texte en lignes | 1 | `column`, `separator` (**littéral**, jamais une regex) | inchangé |
| `string` | `upper`, `lower`, `trim` (espaces) | 1 | `column`, `operation`, `output` | + `output` (`str`) |
| `date_part` | `year`, `quarter`, `month`, `day` d'une date ISO texte | 1 | `column`, `part`, `output` | + `output` (`int32`, null si illisible) |
| `expect` | contrôles qualité (lot L07) ; passe-plat | 1 | `checks` : `not_null`, `unique`, `between`, `regex`, `row_count`, `freshness`, `in_set`, chacun `severity` `error`/`warning` | inchangé |
| `preview` | aperçu des premières lignes (ligne `GRAAL_PREVIEW`) ; passe-plat | 1 | `limit` (1 à 500, défaut 100) | inchangé |
| `deduplicate` | une ligne par clé : la PREMIÈRE selon `order_by` (nulls en dernier) — « la plus récente par client » | 1 | `keys`, `order_by: [{name, direction}]` (colonnes de l'ordre hors clé) | inchangé |
| `regex` | `extract` (groupe `group` de la première correspondance, 0 = toute ; null sinon) ou `replace` (toutes, texte LITTÉRAL) | 1 | `column` (texte), `operation`, `pattern` (sous-ensemble portable, ≤ 256), `group` (0 à 9), `replacement` (sans `\` ni `$`), `output` | + `output` (`str`) |
| `date_parse` | texte daté → texte ISO `AAAA-MM-JJ[ HH:MM:SS]` ; mal formé ou impossible (31/02) : null | 1 | `column` (texte), `format` (liste fermée : `DD/MM/YYYY`, `DD-MM-YYYY`, `DD.MM.YYYY`, `MM/DD/YYYY`, `YYYY-MM-DD`, `YYYYMMDD`, `DD/MM/YYYY HH:MM:SS`, `YYYY-MM-DD HH:MM:SS`, `YYYY-MM-DDTHH:MM:SS`), `output` | + `output` (`str`) |
| `bin` | discrétisation : `labels[i]` pour `edges[i] <= x < edges[i+1]` ; hors bornes ou null : null | 1 | `column` (nombre), `edges` (2 à 51, strictement croissantes), `labels` (une par intervalle, uniques), `output` | + `output` (`str`) |

### Matrice tâche × langage

**OK** = visiteur présent. Pour les 14 tâches de préparation, *OK* veut dire **exécuté** sur
un jeu de données et comparé ligne à ligne (`tests/unit/dag/test_prep_execution.py`,
mesuré le 2026-09-28 : Pandas, Dask, PySpark 4.2, Beam 2.76, Java Spark 3.3.1 et
Flink 1.17.0 sur JDK 17). **Refus** = `UnsupportedTaskError` nommée, levée par
`FrameworkVisitor` à la vérification (400, message `UnsupportedTaskError: task '<type>'
(<id>) is not supported by <langage>: <raison>`) ; sans langage demandé, le langage est
retiré de la liste des frameworks compatibles. Jamais de code approximatif.

| `type` | pandas | pyspark | dask | beam | java | flink | polars | duckdb |
|---|---|---|---|---|---|---|---|---|
| `read`, `write`, `filter`, `join`, `rename`, `drop`, `distinct`, `aggregation`, `print` | OK | OK | OK | OK¹ | OK | OK² | OK⁵ | OK⁵ |
| `order` | OK | OK | OK | refus (historique) | OK | OK | OK | OK |
| `train_model`, `predict_model` | OK | OK | refus | refus | refus | refus | refus | refus |
| `select`, `union`, `sample`, `compute`, `cast`, `fill_null`, `drop_null`, `pivot`, `unpivot`, `string`, `date_part` | OK | OK | OK | OK | OK | OK | OK | OK⁶ |
| `limit` | OK | OK | OK | **refus** : une PCollection n'a pas d'ordre | OK | OK | OK | OK |
| `window` `row_number`, `cumulative_sum` | OK | OK | OK | **refus** : dépend de l'ordre des lignes | OK | OK | OK | OK |
| `window` `rank`, `dense_rank` | OK | OK | **refus** : pas de transformation groupée ordonnée | **refus** | OK | OK | OK | OK |
| `window` `lag`, `lead`, `rolling_sum`, `rolling_mean` (2026-10-27) | OK | OK | **refus** (idem) | **refus** | OK | OK | OK | OK |
| `explode` | OK | OK | OK | OK | OK | **refus** : pas de fonction « chaîne → lignes » sans UDF | OK | OK |
| `deduplicate` (2026-10-27) | OK | OK | OK (`shuffle` par clé) | **refus** : dépend de l'ordre | OK | OK | OK | OK |
| `regex`, `date_parse`, `bin` (2026-10-27) | OK | OK | OK | OK | OK | OK | OK | OK |
| `expect`, `preview` (lot L07) | OK | OK | refus | refus | refus | refus | refus | refus |
| `read`/`write` SQL PostgreSQL | OK | OK | **refus** (422) | refus | OK | OK | refus | refus |
| `read`/`write` SQL MySQL, MariaDB, SQL Server, Oracle (lot L07) | OK³ | OK | **refus** (422) | refus | refus | refus | refus | refus |
| connecteurs `azure`, `sftp`, `hdfs` ; formats `sas7bdat` (lecture), `json` (lot L07) | OK | OK⁴ | refus | refus | refus | refus | refus | refus |
| sources `http` (lecture), `cdc` (lecture) ; `iceberg` (lecture, écriture) (lot L07) | OK | OK⁴ | refus | refus | refus | refus | refus | refus |
| magasins gérés `neo4j`, `qdrant`, `milvus`, `opensearch` (lecture, écriture ; ADR 0120, 2026-11-14) | OK⁷ | OK⁴ ⁷ | refus | refus | refus | refus | refus | refus |
| `cast` vers `vector` (ADR 0120) | OK | OK | refus | refus | refus | refus | refus | refus |

¹ Beam : pas de lecture SQL. ² Flink : pas d'Azure, pas de CSV avec en-tête en écriture.
³ Pandas + SQL Server : `ssl_mode` `require`/`verify` refusé (python-tds exige pyOpenSSL, absent de
l'image). ⁴ PySpark lit et écrit SFTP, sas7bdat, API REST, Iceberg et CDC **par Pandas sur le
driver** (`gr.spark_from_pandas` / `gr.spark_to_pandas`) : volumes modestes, assumé. HDFS et JSON
(hors SFTP) sont natifs Spark.
⁵ Polars, DuckDB : fichiers CSV et Parquet, en local ou sur S3 ; Azure, SFTP, HDFS, SQL, JSON, SAS,
API REST, Iceberg, CDC et modèles sont refusés EN LES NOMMANT (« … is not generated for polars in
this version »). ⁶ DuckDB : deux colonnes dont les noms ne diffèrent que par la casse (`REGION`,
`region`) sont refusées (identifiants insensibles à la casse) ; Polars les garde.
⁷ Magasins gérés (ADR 0120) : REST par le module d'exécution (`requests`, aucun pilote) ; le DAG ne
porte que l'id de la connexion du projet. PySpark : par Pandas sur le driver, comme ⁴.

### Exports Polars et DuckDB (2026-10-27)

Deux langages d'export de plus, choisis pour ce qu'ils apportent hors de graal :

| Langage | Pourquoi | Archive | Exécution |
|---|---|---|---|
| `polars` | le DataFrame mono-nœud le plus rapide de l'écosystème Python (moteur Rust, colonnes Arrow) : ce que Pandas ferait, sur un poste ou un petit pod, sans grappe | `requirements.txt` (`polars>=1.30,<2`), `src/code.py`, `pyproject.toml` | `python src/code.py` |
| `duckdb` | le pipeline en **SQL** qui se relit (analyste, auditeur), se rejoue avec la seule CLI, dans un dialecte proche du standard (une base pour Trino ou dbt) | `requirements.txt` (`duckdb>=1.1,<2`), `src/pipeline.sql`, `src/code.py` (lanceur FIGÉ), `pyproject.toml` | `python src/code.py`, ou `duckdb < src/pipeline.sql` (fichiers locaux) |

Écartés, avec leur raison : **SQL ANSI/Trino** (aucun moyen d'exécuter et de comparer sans serveur
Trino dans les tests unitaires ; le SQL DuckDB en est la base), **dbt** (des modèles SQL : se
construira sur l'export DuckDB, avec `dbt-duckdb`).

- **La référence de sens est Pandas** : `tests/unit/dag/test_export_languages.py` lance l'archive
  Pandas et celle de l'export sur le même CSV et compare les lignes (filtres des 13 opérateurs,
  jointures des quatre types, clés de même nom ou non, colonnes en double `_x`/`_y`, agrégation, tri,
  renommage, suppression, dédoublonnage, affichage, et chaque cas de `prep_cases.py`).
- **DuckDB** : une vue temporaire `"df_<id>"` par tâche (l'échantillon : une table, tiré une fois),
  un `COPY … TO` par écriture. Identifiants entre guillemets (`codegen.sql_ident`), littéraux
  `codegen.ansi_str` / `sql_number` ; le caractère NUL est refusé (422). Le littéral d'un filtre est
  typé selon la colonne (sinon DuckDB convertirait la colonne texte en entier et échouerait).
- **S3** : Polars lit les clés dans l'environnement (`storage_options`, `os.environ[...]`) ; DuckDB
  n'a aucune clé dans le SQL : le lanceur construit le secret à l'exécution depuis l'environnement
  (apostrophes doublées) et charge `httpfs`, qui doit être installé hors du run (**non éprouvé**
  contre un vrai S3 ni MinIO).
- **Schémas connus avant la génération** (`visitors/schema_hints.py`) : remplacer une colonne en
  place, éclater sans changer l'ordre, suffixer une jointure comme Pandas.
- **Écarts assumés avec Pandas** : un filtre sur une valeur nulle suit la logique SQL (`NOT`, `!=`
  écartent la ligne nulle, Pandas la garde) ; `distinct` sur des colonnes garde une ligne
  quelconque en DuckDB (comme Spark) ; deux lignes d'une même clé à égalité sur l'ordre
  (`deduplicate`, fenêtres) : laquelle vient d'abord n'est pas garantie hors Pandas et Polars.
- **Run dans graal (2026-10-27)** : un job low-code `polars` ou `duckdb` se lance dans l'image
  `runtime-images/polars-duckdb` (polars, duckdb, extension `httpfs` préinstallée : aucun
  téléchargement pendant un run). graal-api lit l'image dans `graal.runtime.images.polars-duckdb`
  (`GRAAL_RUNTIME_IMAGE_POLARS_DUCKDB`) ; vide, le lancement répond **501
  `runtime-image/polars-duckdb`**. Le lanceur DuckDB lit `GRAAL_DUCKDB_EXTENSION_DIRECTORY` et coupe
  l'autoinstallation ; Polars lit S3 par `scan_csv`/`scan_parquet` (client natif, sans fsspec).

### Expressions régulières et formats de date portables (2026-10-27)

`src/etl/dag/portable.py`. Un motif `regex` a le même sens en Python `re`, Java, Rust (Polars) et
RE2 (DuckDB) : échappements limités aux métacaractères et à `\d`, `\t`, `\n` ; refusés (422) :
`\w`, `\s`, `\b` (ASCII en Java et RE2, Unicode en Python), `(?…)` autre que `(?:`, références
arrière, quantificateurs possessifs, classes POSIX, `[` ou `&&`/`--`/`~~` dans une classe, `{`
hors quantificateur, répétition au-delà de 1 000. Recherche (pas correspondance entière), sensible
à la casse. Le remplacement est LITTÉRAL (ni `\` ni `$`). Un format de date est vérifié par sa
FORME (expression régulière commune) puis par sa date : un 31/02 donne null partout — Flink relit
la date formatée (son `TO_TIMESTAMP` est tolérant : 31/02 devenait 29/02, mesuré).

### Formes JSON des nœuds du lot L07 (2026-10-10)

```jsonc
// SQL : url fermée, port et schema_db facultatifs, ssl_mode disable|require|verify, mode d'écriture
{"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
  "url": "oracle://db.example", "port": "1521", "db": "FREEPDB1", "schema_db": "VENTES",
  "table": "commandes", "user": "graal", "password": "${secret:db-pass}", "ssl_mode": "require",
  "mode": "append"}}
// SFTP : clé d'hôte obligatoire, password XOR private_key
{"type": "file", "connector": {"type": "sftp", "options": {"host": "sftp.example", "port": 22,
  "username": "graal", "private_key": "${secret:sftp-key}",
  "host_key": "SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8"}},
 "object": {"type": "csv", "header": true, "path": "/upload/clients"}}
// HDFS (authentification simple)
{"type": "file", "connector": {"type": "hdfs", "options": {"namenode": "nn.example",
  "http_port": 9870, "rpc_port": 8020, "user": "graal"}},
 "object": {"type": "json", "path": "/data/clients", "lines": true}}
// sas7bdat (lecture seulement)
{"type": "file", "connector": {"type": "local"},
 "object": {"type": "sas7bdat", "path": "/data/enquete", "encoding": "latin-1"}}
// API REST (lecture)
{"type": "http", "connector": {"type": "http", "options": {"base_url": "https://api.example",
  "auth": {"type": "bearer", "token": "${secret:api-token}"}}},
 "object": {"path": "/v1/clients", "params": {"pays": "FR"}, "records_path": "data.items",
  "pagination": {"type": "cursor", "param": "after", "cursor_path": "meta.next"}, "max_pages": 100},
 "structure": [{"name": "id", "type": "int64"}]}
// Iceberg (lecture : object {"type": "iceberg"} ; écriture : mode append|overwrite|merge)
{"type": "iceberg", "connector": {"type": "iceberg", "options": {"table": "clients"}},
 "object": {"type": "iceberg", "mode": "merge", "keys": ["id"]}}
// CDC PostgreSQL (lecture bornée, une table par tâche)
{"type": "cdc", "connector": {"type": "postgresql_cdc", "options": {"url": "postgresql://db.example",
  "port": 5432, "db": "base", "user": "cdc", "password": "${secret:cdc-pass}", "slot": "graal_clients",
  "publication": "graal_clients_pub", "table": "public.clients", "create": true}},
 "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}]}
// Contrôles qualité
{"id": "qualite", "type": "expect", "dependency": ["lecture"], "params": {"checks": [
  {"check": "not_null", "column": "id"}, {"check": "unique", "columns": ["id"]},
  {"check": "between", "column": "prix", "min": 0, "max": 1000, "severity": "warning"},
  {"check": "regex", "column": "cp", "pattern": "[0-9]{5}"}, {"check": "row_count", "min": 1},
  {"check": "freshness", "column": "maj", "max_age_seconds": 86400},
  {"check": "in_set", "column": "pays", "values": ["FR", "BE"]}]}}
// Aperçu
{"id": "apercu", "type": "preview", "dependency": ["qualite"], "params": {"limit": 100}}
```

Pagination : `{"type": "none"}`, `{"type": "page", "param", "start"?: 1, "size_param"?, "size"?}`,
`{"type": "offset", "param", "limit_param", "limit"}`, `{"type": "cursor", "param", "cursor_path"}`,
`{"type": "link"}`. Authentification : `none`, `bearer` (`token`), `basic` (`username`,
`password`), `header` (`header`, `token`). Lignes de journal et lignage : `CLAUDE.md`, « Contrat avec
graal-api ».

### Magasins gérés non SQL : formes JSON (ADR 0120, 2026-11-14)

Le connecteur ne porte QUE l'id (UUID canonique) d'une connexion du projet ; tout autre champ
(`host`, `port`, `user`, `password`, `api_key`…) est refusé en 422. graal-api lie la connexion au
job (ADR 0109) et pose dans le pod, avec `<P>` = `LOWCODE_CONN_` + l'UUID en MAJUSCULES SANS tirets
(`codegen.connection_env_prefix`) : `<P>_BASE_URL` (schéma compris), `<P>_HOST`, `<P>_PORT`,
`<P>_USER` (vide si sans objet), `<P>_PASSWORD` (mot de passe, ou clé d'API Qdrant / jeton Milvus),
`<P>_SSLROOTCERT` (PEM sous `/etc/graal-connections/`, passé en `verify=` ; vide = magasin système).
`BASE_URL`, `USER` et `PASSWORD` sont obligatoires : une variable absente fait échouer le run avec
un message qui nomme la connexion. Les noms (label, type de relation, propriété, collection, index,
champ, colonne) ont une forme FERMÉE ; un filtre est l'arbre d'opérateurs de la tâche `filter`.

```jsonc
// Neo4j — lecture de nœuds (properties absent = toutes ; limit absent = tout)
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"}},
 "object": {"database": "neo4j", "mode": "nodes", "label": "Personne", "properties": ["id", "nom"], "limit": 1000},
 "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}]}
// Neo4j — lecture de relations : colonnes `source` (a.from_key), `target` (b.to_key), puis les propriétés
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Personne", "from_key": "id",
            "to_label": "Personne", "to_key": "id", "properties": ["depuis"]}}
// Neo4j — écriture de nœuds : UNWIND $rows AS r MERGE (n:`Personne` {`id`: r.key}) SET n += r.props
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "nodes", "label": "Personne", "key": "id", "properties": ["nom"],
            "batch_size": 1000, "create_constraint": true}}
// Neo4j — écriture de relations : MATCH des deux nœuds (par from_key/to_key) puis MERGE ; une
// extrémité absente : relation ignorée, avertissement sur stderr
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Personne", "from_key": "id",
            "to_label": "Personne", "to_key": "id", "source_column": "source", "target_column": "target"}}
// Qdrant — lecture (scroll) : colonnes `id_column`, la charge utile, puis `vector_column`
{"type": "qdrant", "connector": {"type": "qdrant", "options": {"connection": "…"}},
 "object": {"collection": "docs", "with_vectors": true, "fields": ["titre", "lang"], "limit": 10000,
            "id_column": "id", "vector_column": "vector",
            "filter": {"type": "and", "conditions": [{"type": "equal", "left": "lang", "right": "fr"},
                                                     {"type": "greater_or_equal", "left": "annee", "right": "2020"}]}},
 "structure": [{"name": "id", "type": "int64"}, {"name": "titre", "type": "str"}, {"name": "vector", "type": "vector"}]}
// Qdrant — écriture : collection créée si absente ; id entier positif ou UUID ; en-tête api-key
{"type": "qdrant", "connector": {"type": "qdrant", "options": {"connection": "…"}},
 "object": {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
            "distance": "Cosine", "replication_factor": 2, "mode": "upsert", "payload": ["titre"], "batch_size": 256}}
// Milvus — lecture (entities/query, pages sur la clé primaire : `clé > dernière vue`) : limit défaut 10 000,
// sans plafond de fenêtre (2026-11-19)
{"type": "milvus", "connector": {"type": "milvus", "options": {"connection": "…"}},
 "object": {"collection": "docs", "output_fields": ["id", "titre", "emb"], "limit": 10000,
            "filter": {"type": "in", "left": "lang", "right": ["fr", "en"]}}}
// Milvus — écriture : clé Int64 (ids entiers) ou VarChar(512), FloatVector, champ dynamique pour le
// reste, collection en cohérence « Strong », index AUTOINDEX|HNSW, mode upsert|insert|overwrite
{"type": "milvus", "connector": {"type": "milvus", "options": {"connection": "…"}},
 "object": {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
            "metric": "COSINE", "index": "AUTOINDEX", "mode": "upsert", "batch_size": 500}}
// OpenSearch — lecture (_search, tri _id, search_after) ; id_column facultatif reçoit `_id`
{"type": "opensearch", "connector": {"type": "opensearch", "options": {"connection": "…"}},
 "object": {"index": "docs", "fields": ["titre", "meta.lang"], "id_column": "doc_id", "limit": 50000,
            "filter": {"type": "like", "left": "titre", "right": "sorgue"}}}
// OpenSearch — écriture _bulk : mode index|create|upsert (upsert exige id_column) ; index créé si
// absent : chaînes en `keyword` (`ignore_above` 8 191 : au-delà, cherchables par `.text` seulement)
// + sous-champ `<champ>.text` ; knn_vector si vector_column + dimension
{"type": "opensearch", "connector": {"type": "opensearch", "options": {"connection": "…"}},
 "object": {"index": "docs", "id_column": "id", "mode": "upsert", "vector_column": "emb",
            "dimension": 384, "batch_size": 500}}
// Conversion vers le type `vector` (texte JSON « [0.1, 0.2] » ou liste ; illisible → null)
{"id": "vec", "type": "cast", "dependency": ["lecture"], "params": {"columns": [{"name": "emb", "type": "vector"}]}}
```

| Opérateur du filtre | Qdrant | Milvus (expression construite à l'exécution) | OpenSearch (`bool`) |
|---|---|---|---|
| `equal` / `not_equal` | `match.value` (décimal : `range` fermé) / `must_not` | `==` / `!=` | `term` / `must_not term` (exact) |
| `less`, `less_or_equal`, `greater`, `greater_or_equal`, `between` | `range` (nombres seulement) | `<`, `<=`, `>`, `>=`, `(f >= a and f <= b)` | `range` |
| `in` | `match.any` | `f in [...]` | `terms` |
| `like` | `match.text` (sous-chaîne sans index plein texte) | `f like "%v%"` (`%`, `_` et contrôles refusés en 422) | `wildcard *v*` (`*`, `?`, `\` échappés) |
| `not_null` | `must_not is_empty` | `f is not null` | `exists` |
| `and` / `or` / `not` | `must` / `should` / `must_not` | `and` / `or` / `not` | `filter` / `should` (≥ 1) / `must_not` |

Valeurs : chiffres ASCII → entier, `-?\d+\.\d+` → décimal, sinon texte. Le type de colonne `vector`
(liste de float32) : `structure` d'un magasin ou `cast` (Pandas, PySpark) ; ailleurs (structure d'un
CSV, d'une lecture SQL, Polars, DuckDB, Java, Flink) refus NOMMÉ en 422. Une écriture vectorielle
(Qdrant, Milvus, OpenSearch avec `vector_column`) exige que la colonne soit de type `vector` quand
le schéma amont est connu (422 nommé sinon) ; sans schéma, le run vérifie chaque ligne (dimension,
nombres finis). `POST /tasks/{id}/metadata` est refusé (400 nommé) : le moteur n'a pas la connexion.

### Exécuter le code généré (preuve)

```bash
uv run pytest tests/unit/dag/test_prep_execution.py              # Pandas, Dask, Polars, DuckDB
uv run pytest tests/unit/dag/test_export_languages.py            # Polars et DuckDB comparés à Pandas
uv run --group spark pytest tests/unit/dag/test_prep_execution.py # + PySpark (java dans le PATH)
uv run --with 'apache-beam[dataframe]' pytest tests/unit/dag/test_prep_execution.py  # + Beam
# Java Spark et Flink : classpath d'exécution (voir l'en-tête des poms)
mvn -q -f tests/unit/dag/java/classpath/spark/pom.xml dependency:build-classpath -Dmdep.outputFile=$PWD/.spark-classpath.txt
mvn -q -f tests/unit/dag/java/classpath/flink/pom.xml dependency:build-classpath -Dmdep.outputFile=$PWD/.flink-classpath.txt
GRAAL_LOWCODE_JDK=$HOME/.local/opt/jdk-17 \
GRAAL_LOWCODE_SPARK_CLASSPATH=$(cat .spark-classpath.txt) \
GRAAL_LOWCODE_FLINK_CLASSPATH=$(cat .flink-classpath.txt) \
  uv run pytest tests/unit/dag/test_prep_execution.py -k jvm
```

### Ajouter une tâche

1. Paramètres dans `schemas/transforms.py`, valeur dans `TaskType` (`schemas/enums.py`),
   classe dans `schemas/tasks.py`, entrée dans l'union de `schemas/dag.py`.
2. Schéma de sortie dans `visitors/visitor_schema.py`, refus éventuels dans
   `visitors/visitor_framework.py` (`self.unsupported(task, "<langage>", "<raison>")`).
3. Un `@dispatch` dans chaque `languages/<langage>/main_visitor.py` (Pandas, Dask et Beam
   partagent `languages/frames.py`). Toute valeur passe par `codegen.py`.
4. Un cas dans `tests/unit/dag/prep_cases.py` (DAG, schéma, lignes attendues), et dans
   `test_injection.py` pour chaque chaîne de l'utilisateur.

Un connecteur à magasin (ADR 0120) suit `schemas/datastores.py` : connecteur `DatastoreConnector`
(l'id de connexion seulement), objets lecteur/écrivain `extra=forbid`, `read_py`/`write_py` qui
émettent l'appel `gr.<moteur>_read/_write` par `codegen.py`, dispatch dans les deux `io_visitor.py`
(PySpark : `pandas_route`), `DATASTORE_TYPES` (refus nommé des six autres langages), fonctions REST
dans `runtime/graal_runtime.py` (qui REVALIDE chaque nom), cas dans `test_injection.py`,
`test_datastores_generation.py`, `test_graal_runtime.py` (serveur simulé) et
`tests/e2e_connecteurs/test_datastores.py`.

## How to add a new visitor :new:

In order to add a new visitor, some steps should be completed. You can easily access to the different parts using the table of contents below.

1. [Go to Visitor structure section](#file-structure-for-the-new-visitor)
    * `{language}_aggregation_visitor.py`
    * `{language}_buffer.py`
    * `{language}_connector_visitor.py`
    * `{language}_filter_visitor.py`
    * `{language}_io_visitor.py`
    * `{language}_visitor.py`
2. [Go to Visitor Factory section](#visitor-factory)
3. [Go to Tests section](#testing-the-new-language)

For each visitor, each task must be defined according to the syntax of that language. Thus, we must override every method using the `@dispatch(TaskName)` decorator, since polymorphism is not supported in Python.


### File structure for the new visitor

First, add a folder in `/visitors/languages/{language}` where `language` represents the name of the language visitor to be implemented. This folder should contain the following files :
* `{language}_aggregation_visitor.py`
* `{language}_buffer.py`
* `{language}_connector_visitor.py`
* `{language}_filter_visitor.py`
* `{language}_io_visitor.py`
* `{language}_visitor.py`

The file `{language}_aggregation_visitor.py` defines all aggregates (count, min, mean, max, sum) for the visitor. Below is a mock example where the values `NewLanguageBuffer` and `NewLanguageAggregationVisitor` should be replaced with their corresponding value.
````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.data_objects import NewLanguageBuffer
from etl.dag.schemas.params import (
    MeanParams,
    MaxParams,
    MinParams,
    SumParams,
    CountParams,
)

logger = logging.getLogger(__name__)


class NewLanguageAggregationVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = NewLanguageBuffer()
        self.task = task

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        pass

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        pass

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        pass

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        pass

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        pass
````

Then, add a `{Language}Buffer` class. This class represents the way the code is separated into multiple files. All buffers contain at least three parts: `requirements` (packages to download), `modules` (packages to import into the code) and `logic` (code to execute). For some languages (mainly based on Java) some other elements are required such as the `session`.  Here is an [example with Pandas.](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/src/etl/visitors/languages/pandas/pandas_buffer.py)

:warning: All languages based on Python need an additional method `get_python_configuration()` to be implemented. It represents the content of the `pyproject.toml` that will be created.


````python
from multipledispatch import dispatch
from dataclasses import dataclass, field

from etl.dag.visitors.utils import StringBuffer
from etl.dag.visitors.utils import VisitorBuffer
from etl.enums import Separator


# If the language is based on Python, the following method should be implemented.
def get_python_configuration(package: str, description: str, dependencies: list[str]):
    pass


@dataclass
class NewLanguageBuffer(VisitorBuffer):
    requirements: StringBuffer = field(
        # to be completed
    )
    modules: StringBuffer = field(
        # to be completed
    )
    logic: StringBuffer = field(
        # to be completed
    )
````

Then, in the `{language}_connector_visitor.py` file, set up to the connection to local and S3 buckets (if necessary). Here below, the values for `NewLanguageBuffer` and `NewLanguageAggregationVisitor` should again be replaced with the appropriate value.


````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.connectors import S3Connector, LocalConnector
from etl.dag.visitors.data_objects import NewLanguageBuffer

logger = logging.getLogger(__name__)


class NewLanguageConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = NewLanguageBuffer()

    @dispatch(S3Connector)
    def visit(self, connector):
        pass

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass
````

All filter operators: greater than, less than, equal to, not, etc. are defined in `{language}_filter_visitor.py`. Same here, replace `NewLanguageFilterVisitor`by its name and implement all the filters for the given language.

````python
import logging
from multipledispatch import dispatch

from etl.dag.schemas.operators import (
    GreaterOrEqualThanFilter,
    LessOrEqualThanFilter,
    NotEqualFilter,
    NotNullFilter,
    LikeFilter,
    InFilter,
    NotFilter,
    BetweenFilter,
    AndFilter,
    OrFilter,
    GreaterThanFilter,
    LessThanFilter,
    EqualFilter,
)
from etl.dag.visitors.interfaces import IntVisitor

logger = logging.getLogger(__name__)


class NewLanguageFilterVisitor(IntVisitor):
    def __init__(self, dataframe_name: str):
        logger.info("Initializing NewLanguageFilterVisitor")
        self.df = f"df_{dataframe_name}"

    def filter(self, node, op: str, func: bool = False):
        pass

    @dispatch(AndFilter)
    def visit(self, node):
        pass

    @dispatch(OrFilter)
    def visit(self, node):
        pass

    @dispatch(NotFilter)
    def visit(self, node):
        pass

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        pass

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        pass

    @dispatch(LessThanFilter)
    def visit(self, node):
        pass

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        pass

    @dispatch(EqualFilter)
    def visit(self, node):
        pass

    @dispatch(NotEqualFilter)
    def visit(self, node):
        pass

    @dispatch(NotNullFilter)
    def visit(self, node):
        pass

    @dispatch(LikeFilter)
    def visit(self, node):
        pass

    @dispatch(InFilter)
    def visit(self, node):
        pass

    @dispatch(BetweenFilter)
    def visit(self, node):
        pass
````

Next, in the `{language}_io_visitor.py` file specify how to read and write files for all file formats (`csv` and `parquet`). Same again, replace `NewLanguageIOVisitor` by a more relevant class name.

````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.params import CsvWriter, ParquetWriter, CsvReader, ParquetReader
from etl.dag.visitors.data_objects import NewLanguageBuffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class NewLanguageIOVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = NewLanguageBuffer()
        self.task = task

    @dispatch(CsvWriter)
    def visit(self, reader: CsvWriter):
        pass

    @dispatch(ParquetWriter)
    def visit(self, reader: ParquetWriter):
        pass

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        pass

    @dispatch(ParquetReader)
    def visit(self, reader: ParquetReader):
        pass
````


Finally, in the file `{language}_visitor.py` define all the other tasks such as `OrderBy` for sorting a dataframe, `Distinct` to delete duplicates and so on. This is the main visitor. Replace `NewLanguage` by it name in `NewLanguageBuffer`, `NewLanguageAggregationVisitor`, `NewLanguageConnectorVisitor`, `NewLanguageFilterVisitor` & `NewLanguageIOVisitor`. :warning: Be careful to replace the correct name in the package imports (instead of `new_language`).


````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.tasks import (
    FilterTask,
    OrderTask,
    JoinTask,
    RenameTask,
    DropTask,
    ReadTask,
    WriteTask,
    DistinctTask,
    AggTask,
)
from etl.dag.visitors.languages.new_language.new_language_buffer import NewLanguageBuffer
from etl.dag.visitors.languages.new_language.new_language_aggregation_visitor
    import NewLanguageAggregationVisitor
from etl.dag.visitors.languages.new_language.new_language_connector_visitor
    import NewLanguageConnectorVisitor
from etl.dag.visitors.languages.new_language.new_language_filter_visitor
    import NewLanguageFilterVisitor
from etl.dag.visitors.languages.new_language.new_language_io_visitor
    import NewLanguageIOVisitor

logger = logging.getLogger(__name__)


class NewLanguageVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = NewLanguageBuffer()

    def visit_io(self, task):
        visitor = NewLanguageIOVisitor(task=task)
        visitor.visit(task.params.object)
        self.buffer.append(visitor.buffer)

    def visit_connector(self, task):
        visitor = NewLanguageConnectorVisitor()
        visitor.visit(task.params.connector)
        self.buffer.append(visitor.buffer)

    @dispatch(ReadTask)
    def visit(self, task: ReadTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)
    def visit(self, task: WriteTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(FilterTask)
    def visit(self, task: FilterTask):
        visitor = NewLanguageFilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        # to be completed
        self.buffer.logic.append(
            f"{filter_string}"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        visitor = NewLanguageAggregationVisitor(task=task)
        visitor.visit(task.params)
        self.buffer.append(visitor.buffer)

    @dispatch(OrderTask)
    def visit(self, task: OrderTask):
        pass

    @dispatch(RenameTask)
    def visit(self, task: RenameTask):
        pass

    @dispatch(DropTask)
    def visit(self, task: DropTask):
        pass

    @dispatch(JoinTask)
    def visit(self, task: JoinTask):
        pass

    @dispatch(DistinctTask)
    def visit(self, task: DistinctTask):
        pass

````

### Visitor Factory

Then, add new visitor in `VisitorFactory` class (located in [`/visitors/factory.py`](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/src/etl/visitors/factory.py)) so that the new language can be chosen to generate some code.

````python
from etl.dag.visitors.languages.apache_beam.beam_visitor import BeamVisitor
from etl.dag.visitors.languages.dask.dask_visitor import DaskVisitor
from etl.dag.visitors.languages.flink.flink_main_visitor import FlinkVisitor
from etl.dag.visitors.languages.java.java_visitor import JavaVisitor
from etl.dag.visitors.languages.pandas.pandas_visitor import PandasVisitor
from etl.dag.visitors.languages.pyspark.pyspark_visitor import PysparkVisitor
from etl.dag.visitors.languages.dask.new_language_visitor import NewLanguageVisitor
from etl.enums import LanguageType


class VisitorFactory:
    @staticmethod
    def get_visitor(language: LanguageType):
        try:
            if language == LanguageType.BEAM:
                return BeamVisitor()
            elif language == LanguageType.DASK:
                return DaskVisitor()
            elif language == LanguageType.FLINK:
                return FlinkVisitor()
            elif language == LanguageType.JAVA:
                return JavaVisitor()
            elif language == LanguageType.PANDAS:
                return PandasVisitor()
            elif language == LanguageType.PYSPARK:
                return PysparkVisitor()
            else:
                raise AssertionError("Language type is not valid.")
        except AssertionError as exception:
            print(exception)
````

### Testing the new language

In addition, to check the consistency of the visitor with the results of other visitors, we need to ensure that we get the same unified result with E2E tests. To do this, we need to add additional information so that we can run the tests locally before pushing the changes and triggering them in the CI-CD pipeline. In order to perform the tests, a Docker image and execution instructions should be added to the [`/tests/code_output/data/languages_image_exec.json`](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/tests/code_output/data/languages_image_exec.json) file.

````json
{
  "{language}": [
    {
      "image": "{language-image}",
      "working_dir": "",
      "exec_list": [
        "{install requirements}",
        "{run the code}"
      ],
      "dir_structure": "True or False",
      "file_format": "csv"
    }
  ]
}
````
Here is an example for Python pandas.

```json
{
  "pandas": [
    {
      "image": "python:3.11-slim",
      "working_dir": "",
      "exec_list": [
        "pip install -r /mnt/code/requirements.txt",
        "python /mnt/code/code.py"
      ],
      "dir_structure": "False",
      "file_format": "csv"
    }
  ]
}
```

Please refer yourself to the [test section above](#launch-the-tests) to run the tests. :warning: <span style="color:red">**Before merging a branch, all tests should pass.**</span>

## Contributors

* Alexandre Bidon
* David Bodenghien
* Ugo Demy
* Vincent Devillers
* Alanna Devlin-Génin
* Corentin Drault
* Samuel Goutin
* Rania Khouadja

