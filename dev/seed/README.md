# dev/seed — le seed de démonstration, idempotent, contre l'API

Une commande met la plateforme dans l'état de départ du scénario (`docs/strategie/scenario-demo-v0.md`
§1 « Ce que le seed prépare ») ; la rejouer ne change rien ; `--check` dit si l'état y est ; `--reset`
retire ce que le seed a créé, et rien d'autre. Tout passe par le contrat REST (`backend/protocol/…/merged.yaml`),
sauf les données, déposées en S3 direct (voir « Ce que ça crée »).

```sh
uv run dev/demo-data/fetch.py --start-year 2019 --end-year 2026   # une fois : ODRÉ → dev/data/ (84 Mio, ≈4 min)
GRAAL_DEMO_PASSWORD='…' dev/seed/seed.py --api http://localhost:8080   # le seed
dev/seed/seed.py --api http://localhost:8080 --check               # rien n'est créé, code de sortie = état
dev/seed/seed.py --api http://localhost:8080 --reset               # supprime ce que le seed a créé
dev/seed/preflight.sh http://localhost:8080                        # seed + --check + smoke (scénario §6, T-60)
```

Python 3.13 sous `uv` (`pyproject.toml` : httpx, boto3, pyarrow, numpy) ; `uv run pytest` (les 7 pièges,
sans réseau) ; `uv run ruff check .`.

## Options

| Option | Effet |
|---|---|
| `--api URL` | graal-api (défaut `http://localhost:8080`) |
| `--tenant ID` | locataire de démo (défaut `energie-demo`). **`graal-admin` = mode essai** : pas de création de locataire ni d'utilisateur, `platform-admin` joue claire, le bucket S3 s'appelle `graal-admin` |
| `--check` / `--reset` | vérifier sans créer / supprimer ce que le seed a créé |
| `--sans-donnees` · `--garder-donnees` · `--sans-csv` | ne pas toucher au S3 · `--reset` conserve le S3 · ne pas déposer le CSV brut 2025 (38 Mio) |
| `--ouvrir-grant` | **dev seulement** : si le grant `password` de `graal-ui` est fermé sur le realm, l'ouvrir par l'admin `master` (même geste que `bootstrap.sh --direct-grants`) |
| `--mesurer-run` | `POST /jobs/{id}/runs` est tenté et son code cité ; le run créé, s'il l'est, est supprimé |
| `--kubeconfig F [--contexte-k8s C]` | créer l'infrastructure `ce-cluster` (sinon : bloqué par le chantier 12) |
| `--reset-locataire` | `--reset` : supprimer aussi le locataire **et son realm** — refusé si le locataire ne porte pas la marque du seed |
| `--reset-force` | `--reset` : supprimer même sans la marque (locataire d'essai dont on est sûr ; ne lève pas la protection du locataire) |
| `--etapes a,b` | sous-ensemble d'étapes (préfixes de nom) |

Codes de sortie : `0` tout en place · `1` un objet manque ou a échoué · `2` (seed) une étape est bloquée par un
chantier · `3` (`--check`) le locataire de démo est absent. Un ○ (bloqué) n'est pas un rouge en `--check` :
c'est une décision en attente, comme A5 du smoke.

## Variables

| Variable | D'où | Rôle |
|---|---|---|
| `GRAAL_DEMO_PASSWORD` | environnement (ou `dev/.env`) | mot de passe de `claire` et `admin-demo` — **jamais écrit** par le seed |
| `GRAAL_SEED_CLIENT_SECRET`, `PLATFORM_ADMIN_PASSWORD`, `KEYCLOAK_ADMIN_USERNAME/PASSWORD`, `KEYCLOAK_URL` | `dev/.env` (posé par `dev/keycloak/bootstrap.sh`) | jeton machine `graal-seed` ; mode essai ; `--ouvrir-grant` |
| `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `GRAAL_S3_PORT` | `dev/.env`, sinon `docker compose config` | SeaweedFS — même source de vérité que `dev/lib/common.sh`, rien de recopié |
| `GRAAL_SEED_S3_ENDPOINT` | facultatif (défaut `http://localhost:<GRAAL_S3_PORT>`) | d'où le **seed** écrit les données ; sur le cluster `dev` : le RGW Ceph `http://10.0.40.1` |
| `GRAAL_SEED_S3_ENDPOINT_INTERNE` | facultatif (défaut `http://seaweedfs:8333`) | l'endpoint S3 **vu par l'API** (réseau compose de `dev/api-image.sh`) ; sur k3d : `http://host.k3d.internal:8333` |
| `GRAAL_SEED_BUCKET` | facultatif (défaut = nom du locataire) | nom du bucket S3 |
| **écrites** : `GRAAL_MCP_CLIENT_ID`, `GRAAL_MCP_CLIENT_SECRET`, `GRAAL_MCP_REALM`, `GRAAL_MCP_TENANT` | → `dev/.env` (chmod 600, gitignoré) | l'application `agent-mcp` ; retirées par `--reset` |

| `GRAAL_SEED_UTILISATEUR` | facultatif (défaut `claire`) | qui porte le jeton d'utilisateur ; utile quand `claire` préexiste avec un mot de passe inconnu |

`dev/.env` est lu **clé par clé**, jamais sourcé ; l'environnement explicite gagne toujours.

## `--reset` ne supprime QUE ce que le seed a créé

Chaque objet créé est **marqué** deux fois : la mention `créé par dev/seed` dans sa `description`, et son
identifiant dans `dev/data/seed-etat-<locataire>.json` (gitignoré). `--reset` exige l'une des deux et
**épargne** tout le reste : un homonyme (`claire` d'un autre chantier), un projet trouvé par nom, un
locataire qu'il n'a pas créé. Le locataire n'est jamais supprimé sans `--reset-locataire`, et jamais s'il
n'est pas marqué.

Pourquoi ce luxe : sans ces garde-fous, le seed a détruit des objets d'un autre chantier (voir
`docs/handoff/J3-14.md` §« ce que j'ai cassé »). Le double marquage est nécessaire parce que
`GET /users` rend `description: null` — le backend ne la persiste pas — et parce qu'un objet trouvé
par nom n'est pas forcément le nôtre.

## Ce que ça crée (dans l'ordre), et comment c'est vérifié

| # | Objet | Comment | Idempotence (`--check`) |
|---|---|---|---|
| 1 | `s3://<bucket>/raw/eco2mix/year=YYYY/`, `raw/temperature/year=YYYY/` (Parquet zstd, 4 régions, moyenne quotidienne, 2019→2026), `raw/eco2mix-brut/…-2025.csv`, **`curated/` vidé** | **S3 direct** (boto3 → SeaweedFS) — pas `POST /buckets/{id}/data` : l'API ne téléverse qu'en multipart depuis la console, et 39 Mio n'ont rien à faire dans son processus. Un objet n'est renvoyé que si son MD5 diffère de l'ETag en place | 16 clés attendues + `curated/` vide |
| 2 | Locataire `energie-demo` | `GET /tenants` puis `POST /tenants` (jeton `graal-seed`, `X-Tenant: graal-admin`) | par `id` |
| 3 | Utilisateurs `claire` (Tenant Privileged + Bucket Owner) et `admin-demo` (Tenant Administrator) | `POST /users` puis `POST /assignments` (jeton `graal-seed`, principal `user`) | par `username` ; droits par `GET /permissions` |
| 4 | Projet `previsions` | `POST /projects` par **claire** (jeton `password` sur `graal-ui` du realm du locataire — un jeton machine rend `MISSING_OWNER`) | par `name` |
| 5 | Groupe `data-team` + Project Contributor sur `previsions` | `POST`/`DELETE /groups` par `admin-demo` (`/group/create` et `/group/delete` depuis le lot E : Tenant Administrator seul), `POST /assignments` (principal `group`) | par `name` ; `GET /permissions` |
| 6 | Application `agent-mcp` + Project Contributor (pas Owner : « sans outil de suppression ») | `POST /applications` par claire (crée le client Keycloak dont le `clientId` = l'id de l'application), secret → `dev/.env`, `POST /assignments` (principal `client`, id = l'id de l'application, cf. `AbstractRbacService`) | par `name` ; `dev/.env` ; `GET /permissions` |
| 7 | Bucket déclaré à graal (`uri` de type `s3`, endpoint interne) | `POST /buckets` par claire | par `name` |
| 8 | Catalogue : couche `raw`, base `energie_demo`, tables `eco2mix` (14 champs) et `temperature` (7) | `/layers`, `/layers/raw/databases`, `…/tables`, `…/fields` — les descriptions citent la **couverture mesurée** (piège 6) | par `technical_name`, champ par champ |
| 9 | DAG `previsions-conso-temperature` à 80 % (2 lectures S3, jointure, filtre ; **manquent** agrégation et écriture Parquet — l'acte 3) | `POST /graphs`, `metadata.flow` au format de la console (`web/apps/console/src/features/editor/graph-flow.ts`), `compatible_framework` | par `name`, 4 nœuds |
| 10 | Identité `previsions-runner` + job `job_conso_temp` (python, `options.file`, `identity_id`) | `POST /identities`, `POST /libraries` (multipart : le code `jobs/job_conso_temp.py`), `POST /projects/{id}/jobs` | par `name` |
| 11 | Expérience `previsions-conso` + 2 runs avec métriques `rmse`/`r2` | `POST …/experiments`, `…/runs`, `…/metrics?key=&value=&step=&timestamp=` | par `name`, ≥ 2 runs |
| 12 | Infrastructure `ce-cluster` | `POST /infrastructures` (jeton `graal-seed` → infrastructure globale) — seulement avec `--kubeconfig` | par `name` |

`jobs/job_conso_temp.py` est **exécutable hors de graal** (preuve n° 1 du positionnement §5.2) : pyarrow
seul, S3 par l'environnement (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `GRAAL_S3_ENDPOINT`, `GRAAL_BUCKET`).
Mesuré le 2026-09-25 contre SeaweedFS : 10 808 lignes jointes, 360 lignes région×mois écrites sous
`curated/conso_temperature/` en 2,0 s ; le seed suivant a purgé `curated/` (8 objets), comme attendu.

## Les sept pièges du jeu de données (`graal_seed/donnees.py`, un test chacun)

| # | Piège (scénario §1) | Traitement | Mesuré sur les données réelles (2019→2026) |
|---|---|---|---|
| 1 | CSV `;` + BOM UTF-8 | `lire_csv_brut` retire le BOM, `delimiter=';'`, assertion sur la première colonne | le CSV brut 2025 (210 240 lignes) se lit, `eolien` typé texte |
| 2 | `eolien` texte avec `ND` | `caster_eolien` : `ND` → nul, cast `int64`, compte des `ND` vérifié | 0 `ND` dans les Parquet (déjà castés par `fetch.py`) ; traité sur le CSV brut |
| 3 | `date_heure` UTC ≠ `date`+`heure` local | agrégation sur `date` (local) ; les 8 fichiers annuels sont **concaténés puis repartitionnés par année locale** : les exports ODRÉ sont découpés sur l'UTC, le fichier 2019 contient la première heure locale de 2020 | 34 568 lignes changeraient de jour si l'on agrégeait sur l'UTC |
| 4 | `nature` définitives / consolidées | `dedoublonner_nature` : une ligne par (région, `date_heure`), définitives d'abord | 420 808 définitives (→ 2024-12-31) / 104 816 consolidées (2025 → 2026-06-30) ; 64 doublons — tous au passage à l'heure d'été (02:00 et 03:00 local, même instant UTC, mêmes valeurs) |
| 5 | `column_30` | `supprimer_colonnes_residuelles` + `verifier_schema` (le schéma produit = le schéma déclaré au catalogue) | 0 colonne résiduelle dans les Parquet |
| 6 | fiche du portail fausse | `couverture` mesurée, citée dans la description des tables | éCO2mix 2019-01-01 → 2026-06-30 ; températures 2019-01-01 → 2026-08-30 |
| 7 | 2,8 M de lignes au pas de 30 min | `filtrer_regions` (11, 44, 53, 76) + `agreger_par_jour` (48 pas/jour, 46 au changement d'heure) | 1 577 064 lignes → 10 952 jours×régions ; 39,0 Mio déposés (dont 38,4 de CSV brut) en 18 s |

Écart de type constaté en plus : `code_insee_region` est `int64` dans l'export température et `string` dans
éCO2mix — aligné en texte sur deux chiffres, sinon la jointure de l'acte 3 rendrait zéro ligne.

## Ce que ça ne crée pas (et pourquoi)

- **Le locataire, tant que le chantier 11 n'a pas livré** : `POST /tenants` → `501 feature_disabled / tenant-secret-store`.
  Tout ce qui en dépend est marqué ○ « bloqué par 11 » sans être tenté. `--check` rend alors 3, et S1 du smoke est ○.
- **La déclaration du bucket** (`POST /buckets`) : même 501 — les clés S3 d'un bucket passent par le magasin
  de secrets du locataire. Les données, elles, sont en place (S3 direct).
- **La bibliothèque du job** : `POST /libraries` → `400 TENANT_CONFIGURATION_ERROR` tant que les métadonnées
  `libraries-blob-storage-*` du locataire ne sont pas posées (provisionnement, chantier 11). Le job est créé sans.
- **Le run** : `POST /jobs/{id}/runs` → 500 « Need at least an infrastructure or a device » (chantier 12).
- **L'appartenance de `claire` au groupe `data-team`** : le contrat n'a aucune route ni table d'appartenance
  (`Group` sans membres, `Principal` = `Identity | User`) ; le RBAC n'évalue pas les groupes. L'affectation du
  groupe existe, elle est décorative.
- **Les paramètres des runs d'expérience** : `POST …/params` → 500 (la requête SQL exige `step` et `timestamp`,
  que la route n'a pas). Les métriques passent (200) ; les paramètres sont dans la description du run.
- **Rien n'est jamais écrit dans un fichier suivi par git** : le seul secret produit (`agent-mcp`) va dans `dev/.env`.

Défaut backend à signaler (hors périmètre, mesuré) : `GET /assignments` rend 400 dès qu'une affectation porte
un principal `client` ou `group` (`RoleManager : Unknown principal type client`). Le seed vérifie donc les
droits par `GET /permissions` et garde les identifiants d'affectation qu'il crée dans
`dev/data/seed-etat-<locataire>.json` (gitignoré) pour pouvoir les supprimer au `--reset`.

## Voir aussi

`../demo-data/README.md` (les sources, la licence Etalab, l'attribution) · `../smoke/smoke.sh` (S1) ·
`docs/handoff/J3-14.md` (le rapport du chantier) · `docs/strategie/scenario-demo-v0.md` §1 et §6.
