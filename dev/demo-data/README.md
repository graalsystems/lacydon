# dev/demo-data — données de démo (ODRÉ)

Scripts dans ce dossier (suivis par git). Les données téléchargées vont dans
`dev/data/` (gitignoré, jamais commité — voir `.gitignore:45`).

## Sources

| Jeu de données | Id | Éditeur | URL fiche | Export API |
|---|---|---|---|---|
| Données éCO2mix régionales consolidées et définitives | `eco2mix-regional-cons-def` | RTE | https://odre.opendatasoft.com/explore/dataset/eco2mix-regional-cons-def/ | https://odre.opendatasoft.com/api/v2/catalog/datasets/eco2mix-regional-cons-def/exports/parquet |
| Température quotidienne régionale (depuis janvier 2016) | `temperature-quotidienne-regionale` | Weathernews France | https://odre.opendatasoft.com/explore/dataset/temperature-quotidienne-regionale/ | https://odre.opendatasoft.com/api/v2/catalog/datasets/temperature-quotidienne-regionale/exports/parquet |

Les deux ids ont été vérifiés directement via l'API catalogue Opendatasoft
(`GET /api/v2/catalog/datasets/<id>`) le 2026-09-24, pas seulement supposés.

## Licence et attribution

**Licence Ouverte v2.0 (Etalab)** pour les deux jeux de données —
https://www.etalab.gouv.fr/wp-content/uploads/2017/04/ETALAB-Licence-Ouverte-v2.0.pdf

Texte d'attribution à reprendre dans la démo / le site (fr) :

> Données : « Données éCO2mix régionales consolidées et définitives », RTE, et
> « Température quotidienne régionale », Weathernews France — mises à disposition
> par Open Data Réseaux Énergies (ODRÉ, odre.opendatasoft.com) sous
> Licence Ouverte v2.0 (Etalab).

éCO2mix précise un quota de 50 000 appels API/mois/utilisateur (anti-abus). Un run
complet de `fetch.py` (2019-2025, 2 jeux, + 1 année CSV brute) = 29 requêtes HTTP —
largement sous le quota.

## Champs conservés

Tous les champs renvoyés par l'export Opendatasoft sont conservés, avec 2 retouches
faites par `fetch.py` (`clean_table()`) :
- la colonne `column_30` (éCO2mix) est un artefact d'export entièrement vide
  (séparateur final orphelin côté Opendatasoft) → supprimée ;
- le champ `eolien` (éCO2mix) est typé texte côté API alors qu'il est numérique →
  recasté en `int64` en best-effort (si le cast échoue sur une année donnée, la
  colonne est laissée en texte et un avertissement est loggé).

**éCO2mix régional** (pas 30 min, ~12 régions métropolitaines — la Corse n'est pas
gérée par RTE) : `code_insee_region`, `libelle_region`, `nature`, `date`, `heure`,
`date_heure`, `consommation`, `thermique`, `nucleaire`, `eolien`, `solaire`,
`hydraulique`, `pompage`, `bioenergies`, `ech_physiques`, `stockage_batterie`,
`destockage_batterie`, `eolien_terrestre`, `eolien_offshore`, et les taux
`tco_*`/`tch_*` par filière (couverture / charge, en %).

**Température quotidienne régionale** (13 régions, dont Corse) : `id`, `date`,
`code_insee_region`, `region`, `tmin`, `tmax`, `tmoy` (°C).

## Comment lancer

```bash
uv run dev/demo-data/fetch.py                                   # 2019-2025, les 2 jeux, + 1 année CSV brute
uv run dev/demo-data/fetch.py --start-year 2022 --end-year 2025 # sous-période
uv run dev/demo-data/fetch.py --datasets eco2mix-regional-cons-def
uv run dev/demo-data/fetch.py --skip-raw-csv
```

Script = `uv run` avec métadonnées de dépendances inline (PEP 723, `requests` +
`pyarrow`) — aucune installation préalable requise au-delà de `uv`.

Sortie : `dev/data/<dataset_id>/year=<YYYY>/data.parquet` (partitionné Hive,
compression zstd), plus `dev/data/eco2mix-regional-cons-def/raw/
eco2mix-regional-cons-def-2025.csv` (une année brute, non convertie, gardée pour
l'étape d'ingestion de la démo — 2025 est la dernière année pleinement
« définitive » au 2026-09-24, cf. le décalage de publication décrit sur la fiche
ODRÉ). Choix : une seule année brute, sur éCO2mix (le jeu utilisé dans le pipeline
de démo « éditeur → export PySpark/Pandas ») ; la température n'a pas besoin de
version brute (elle est ~50x plus petite et n'est utilisée que déjà en Parquet dans
la régression consommation~température).

Chaque année est vérifiée après téléchargement contre `GET .../records?limit=1`
(`total_count`) — le script sort en erreur (code 1) si un compte ne correspond pas.

## Résultat du run du 2026-09-24 (référence, valeurs réelles)

| Dataset | Années | Lignes | Taille Parquet |
|---|---|---|---|
| eco2mix-regional-cons-def | 2019-2025 | 1 472 832 | 41,9 MiB (7 fichiers, 2,6-6,8 MiB/an) |
| temperature-quotidienne-regionale | 2019-2025 | 32 851 | 0,4 MiB (7 fichiers, ~58 KiB/an) |
| **Total Parquet** | | **1 505 683** | **42,4 MiB** |
| + CSV brut eco2mix 2025 | 2025 | 210 240 | 38,4 MiB |

Durée totale du run initial (premier poste, 2026-09-24) : 215 s, 0 écart. Taille totale
de `dev/data/` : 80 Mio.

**Re-vérifié le 2026-09-24 sur un second poste** : `uv run dev/demo-data/fetch.py`
relancé en entier, **mêmes lignes, mêmes tailles à l'octet près** que ci-dessus
(1 505 683 lignes Parquet, 42,4 MiB ; CSV brut 2025 : 210 240 lignes, 39 339,2 KiB ≈
38,4 MiB) — la donnée est stable et reproductible. Deux différences par rapport au
run initial :
1. **Durée : 599 s (~10 min)**, contre 215 s sur le premier poste — réseau sortant nettement
   plus lent sur ce poste vers `odre.opendatasoft.com` (constaté aussi vers
   `dl-cdn.alpinelinux.org` et `pypi.org` pendant les builds d'images : quelques
   dizaines à ~150 KiB/s en pointe, pas de coupure, juste lent). À anticiper pour
   tout re-run futur sur ce poste.
2. **Faux positif de vérification sur eco2mix 2019** : le script a affiché
   `MISMATCH` (210 240 lignes téléchargées vs 202 720 `total_count` attendu) et est
   sorti en code 1 — **⚠ mais la commande complète était
   `uv run dev/demo-data/fetch.py 2>&1 | tail -100`, et le code de sortie du pipe
   est celui de `tail` (0), pas celui de `fetch.py` : un run scripté qui ne
   regarderait que `$?` verrait un succès alors que le script signale un écart.**
   Vérifié : les 210 240 lignes sont **correctes**, pas un bug de téléchargement —
   confirmé par une requête d'agrégation `group_by=libelle_region` sur la même
   période (12 régions × 17 520 lignes = 210 240, une seule valeur de `nature`
   = "Données définitives"), qui correspond exactement au Parquet téléchargé. Le
   `total_count` renvoyé par `/records?limit=1` est donc lui-même une estimation
   Opendatasoft (agrégation Elasticsearch approximative), pas une vérité absolue —
   il a été juste dans 13 cas sur 14 ce jour-là, faux sur le 14e. **Recommandation
   pour un futur run** : ne pas traiter la sortie non-nulle de `fetch.py` comme une
   alerte automatique bloquante sans revérifier par agrégation (`group_by`) comme
   fait ici ; et ne jamais piper `fetch.py` dans `tail`/`head` sans vérifier
   `${PIPESTATUS[0]}` (zsh : `$pipestatus[1]`), sous peine de perdre le vrai code
   de sortie.

Note : l'année 2019 pèse ~2,7 MiB contre 6-7 MiB pour 2020-2025 — pas une anomalie,
plusieurs colonnes (`stockage_batterie`, `eolien_terrestre`/`eolien_offshore`) sont
majoritairement vides/constantes en 2019 (introduites plus tard) et compressent
beaucoup mieux en zstd.
