# SPDX-License-Identifier: Apache-2.0
"""Les données de la démo : d'ODRÉ (Parquet de `dev/demo-data/fetch.py`) à `s3://energie-demo/raw/`.

Les sept pièges du scénario (`docs/strategie/scenario-demo-v0.md` §1) sont traités ICI, hors scène,
chacun par une fonction et **une assertion** (`Piege`) — le seed s'arrête si un piège n'est pas
réellement neutralisé, il ne suppose pas.

| # | Piège | Fonction |
|---|---|---|
| 1 | CSV séparé par `;` avec BOM UTF-8 | `lire_csv_brut` |
| 2 | `eolien` texte, valeur `ND` (ou `-`, et une année ENTIÈRE en texte quand les autres sont en entiers) | `concatener`, `caster_eolien` |
| 3 | `date_heure` en UTC, `date`+`heure` en heure locale | `agreger_par_jour` (clé = `date`, jamais `date_heure`) |
| 4 | `nature` définitives / consolidées | `dedoublonner_nature` |
| 5 | colonne résiduelle `column_30` | `supprimer_colonnes_residuelles` |
| 6 | description du portail fausse (« depuis 2021 ») | `couverture` (mesurée, citée dans le catalogue) |
| 7 | 2,8 M de lignes au pas de 30 min | `agreger_par_jour` + `filtrer_regions` (4 régions, moyenne quotidienne) |
"""

from __future__ import annotations

import io
import re
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.csv as pacsv
import pyarrow.parquet as pq

# Les quatre régions du scénario, par code INSEE (libellés tels que RTE les écrit).
REGIONS: dict[str, str] = {"11": "Île-de-France", "44": "Grand Est", "53": "Bretagne", "76": "Occitanie"}

# Colonnes de puissance (MW) moyennées par jour. Les taux tco_*/tch_* sont laissés de côté :
# une moyenne de taux n'a pas de sens sans pondération, et la démo n'en a pas besoin.
COLONNES_MESURE = (
    "consommation",
    "thermique",
    "nucleaire",
    "eolien",
    "solaire",
    "hydraulique",
    "pompage",
    "bioenergies",
    "ech_physiques",
)

NATURE_DEFINITIVE = "Données définitives"
NATURE_CONSOLIDEE = "Données consolidées"
_COLONNE_RESIDUELLE = re.compile(r"^column_\d+$")

# Schémas ATTENDUS des tables déposées (c'est aussi ce que le catalogue déclare) : le seed vérifie
# que ce qu'il produit y correspond, champ par champ, plutôt que de déclarer ce qu'il croit produire.
SCHEMA_ECO2MIX_JOUR: list[tuple[str, str, bool, str]] = [
    ("code_insee_region", "string", False, "Code INSEE de la région (clé de jointure)"),
    ("libelle_region", "string", False, "Libellé de la région"),
    ("date", "date32[day]", False, "Jour en heure locale (clé de jointure ; jamais dérivé de date_heure UTC)"),
    ("nature", "string", False, "Données définitives ou consolidées (RTE)"),
    ("consommation", "double", True, "Consommation moyenne du jour, MW"),
    ("thermique", "double", True, "Production thermique moyenne du jour, MW"),
    ("nucleaire", "double", True, "Production nucléaire moyenne du jour, MW"),
    ("eolien", "double", True, "Production éolienne moyenne du jour, MW (ND → nul)"),
    ("solaire", "double", True, "Production solaire moyenne du jour, MW"),
    ("hydraulique", "double", True, "Production hydraulique moyenne du jour, MW"),
    ("pompage", "double", True, "Pompage moyen du jour, MW (négatif)"),
    ("bioenergies", "double", True, "Production bioénergies moyenne du jour, MW"),
    ("ech_physiques", "double", True, "Échanges physiques moyens du jour, MW"),
    ("nb_mesures", "int64", False, "Nombre de pas de 30 min agrégés (48 pour un jour complet)"),
]
SCHEMA_TEMPERATURE: list[tuple[str, str, bool, str]] = [
    ("id", "string", True, "Identifiant Weathernews"),
    ("date", "date32[day]", False, "Jour (clé de jointure)"),
    ("code_insee_region", "string", False, "Code INSEE de la région (clé de jointure)"),
    ("region", "string", False, "Libellé de la région"),
    ("tmin", "double", True, "Température minimale du jour, °C"),
    ("tmax", "double", True, "Température maximale du jour, °C"),
    ("tmoy", "double", True, "Température moyenne du jour, °C"),
]


class Piege(AssertionError):
    """Un piège du scénario n'est PAS neutralisé : le numéro dit lequel, le message dit la mesure."""

    def __init__(self, numero: int, message: str) -> None:
        super().__init__(f"piège {numero} : {message}")
        self.numero = numero


@dataclass
class Rapport:
    """Ce que la préparation a mesuré, pour le journal et le catalogue (piège 6)."""

    lignes_entree: int = 0
    lignes_sortie: int = 0
    colonnes_supprimees: list[str] = field(default_factory=list)
    eolien_nd: int = 0
    doublons_nature: int = 0
    lignes_changeant_de_jour_si_utc: int = 0
    couverture: tuple[str, str] = ("", "")
    natures: dict[str, int] = field(default_factory=dict)


# ── piège 1 ─────────────────────────────────────────────────────────────────────────────────────
def lire_csv_brut(source: Path | bytes) -> pa.Table:
    """Lit l'export CSV d'ODRÉ : séparateur `;`, BOM UTF-8 en tête.

    Le BOM est retiré AVANT le parseur : sinon la première colonne s'appelle `\\ufeffcode_insee_region`
    et n'est plus adressable. `ND` reste du texte à cette étape (c'est `caster_eolien` qui le traite,
    et qui doit le voir passer)."""
    octets = source if isinstance(source, bytes) else Path(source).read_bytes()
    if octets.startswith(b"\xef\xbb\xbf"):
        octets = octets[3:]
    table = pacsv.read_csv(
        io.BytesIO(octets),
        parse_options=pacsv.ParseOptions(delimiter=";"),
        convert_options=pacsv.ConvertOptions(null_values=[""], strings_can_be_null=True),
    )
    premiere = table.column_names[0]
    if premiere != "code_insee_region" or any(nom.startswith("﻿") for nom in table.column_names):
        raise Piege(1, f"première colonne « {premiere} » : BOM ou séparateur non traité")
    return table


# ── piège 5 ─────────────────────────────────────────────────────────────────────────────────────
def supprimer_colonnes_residuelles(table: pa.Table) -> tuple[pa.Table, list[str]]:
    """Retire toute colonne `column_N` (artefact d'export : séparateur final orphelin)."""
    residuelles = [nom for nom in table.column_names if _COLONNE_RESIDUELLE.match(nom)]
    if residuelles:
        table = table.drop_columns(residuelles)
    restantes = [nom for nom in table.column_names if _COLONNE_RESIDUELLE.match(nom)]
    if restantes:
        raise Piege(5, f"colonnes résiduelles encore présentes : {restantes}")
    return table, residuelles


# ── piège 2 ─────────────────────────────────────────────────────────────────────────────────────
# Les marqueurs d'absence d'ODRÉ : `ND` ; `-` dans le fichier 2025 (mesuré le 2026-11-08 : 12 lignes sur 210 240,
# toute l'année typée texte alors que 2019-2024 sont en entiers).
EOLIEN_ABSENT = ("ND", "-")


def caster_eolien(table: pa.Table) -> tuple[pa.Table, int]:
    """`eolien` est typé texte par l'API et contient `ND` (ou `-`) : cast explicite, marqueur → nul.

    Rend le nombre de marqueurs rencontrés ; l'assertion vérifie que chaque marqueur est devenu un nul
    et rien d'autre (aucune valeur numérique perdue)."""
    if "eolien" not in table.column_names:
        raise Piege(2, "colonne eolien absente")
    colonne = table["eolien"]
    if not pa.types.is_string(colonne.type):
        return table, 0
    nuls_avant = colonne.null_count
    est_nd = pc.is_in(colonne, value_set=pa.array(EOLIEN_ABSENT, pa.string()))
    nd = int(pc.sum(pc.fill_null(est_nd, False)).as_py() or 0)
    nettoyee = pc.if_else(pc.fill_null(est_nd, False), pa.scalar(None, pa.string()), colonne)
    castee = pc.cast(nettoyee, pa.int64())
    if castee.null_count != nuls_avant + nd:
        raise Piege(2, f"{castee.null_count} nuls après cast, attendu {nuls_avant + nd} ({nd} ND)")
    return table.set_column(table.column_names.index("eolien"), "eolien", castee), nd


# ── piège 7 (a) ─────────────────────────────────────────────────────────────────────────────────
def filtrer_regions(table: pa.Table, colonne: str = "code_insee_region") -> pa.Table:
    """Garde les quatre régions du scénario ; exige que les quatre soient présentes."""
    codes = pa.array(list(REGIONS), pa.string())
    filtree = table.filter(pc.is_in(pc.cast(table[colonne], pa.string()), value_set=codes))
    presentes = set(pc.unique(pc.cast(filtree[colonne], pa.string())).to_pylist())
    if presentes != set(REGIONS):
        raise Piege(7, f"régions présentes {sorted(presentes)} ≠ attendues {sorted(REGIONS)}")
    return filtree


# ── piège 4 ─────────────────────────────────────────────────────────────────────────────────────
def dedoublonner_nature(table: pa.Table) -> tuple[pa.Table, int]:
    """Une seule ligne par (région, date_heure) : « définitives » l'emporte sur « consolidées ».

    Le jeu ODRÉ mêle les deux natures ; si un même pas de temps existe dans les deux, la moyenne du
    jour le compterait deux fois. On trie par rang de nature puis on garde la première occurrence."""
    if table.num_rows == 0:
        return table, 0
    rang = pc.if_else(
        pc.equal(table["nature"], NATURE_DEFINITIVE),
        pa.scalar(0, pa.int8()),
        pc.if_else(pc.equal(table["nature"], NATURE_CONSOLIDEE), pa.scalar(1, pa.int8()), pa.scalar(2, pa.int8())),
    )
    table = table.append_column("_rang", pc.fill_null(rang, 2))
    table = table.sort_by([("code_insee_region", "ascending"), ("date_heure", "ascending"), ("_rang", "ascending")])
    codes = table["code_insee_region"].to_numpy()
    instants = table["date_heure"].to_numpy()
    garder = np.ones(table.num_rows, dtype=bool)
    garder[1:] = (codes[1:] != codes[:-1]) | (instants[1:] != instants[:-1])
    doublons = int((~garder).sum())
    table = table.filter(pa.array(garder)).drop_columns(["_rang"])
    cles = table.group_by(["code_insee_region", "date_heure"]).aggregate([("nature", "count")])
    if cles.num_rows != table.num_rows:
        raise Piege(4, f"{table.num_rows - cles.num_rows} (région, date_heure) encore en double")
    return table, doublons


# ── piège 3 (mesure) ────────────────────────────────────────────────────────────────────────────
def lignes_changeant_de_jour_si_utc(table: pa.Table) -> int:
    """Combien de lignes changeraient de jour si l'on dérivait le jour de `date_heure` (UTC).

    En hiver, `heure = 00:00` local ↔ `date_heure = …T23:00Z` la veille : agréger sur la date UTC
    décale ces lignes d'un jour. Ce compte est journalisé pour prouver que le piège est réel."""
    if table.num_rows == 0:
        return 0
    jour_utc = pc.cast(pc.cast(table["date_heure"], pa.timestamp("ms")), pa.date32())
    jour_local = pc.cast(table["date"], pa.date32())
    return int(pc.sum(pc.cast(pc.not_equal(jour_utc, jour_local), pa.int64())).as_py() or 0)


# ── pièges 3 et 7 (b) ───────────────────────────────────────────────────────────────────────────
def agreger_par_jour(table: pa.Table) -> pa.Table:
    """Moyenne quotidienne par région, clé = `date` (heure locale), jamais `date_heure`."""
    mesures = [c for c in COLONNES_MESURE if c in table.column_names]
    if not mesures:
        raise Piege(7, "aucune colonne de mesure à agréger")
    base = table.select(["code_insee_region", "libelle_region", "date", "nature", *mesures])
    base = base.set_column(2, "date", pc.cast(base["date"], pa.date32()))
    for c in mesures:
        base = base.set_column(base.column_names.index(c), c, pc.cast(base[c], pa.float64()))
    agregats = [(c, "mean") for c in mesures] + [("nature", "min"), ("nature", "count")]
    jour = base.group_by(["code_insee_region", "libelle_region", "date"]).aggregate(agregats)
    renommage = {f"{c}_mean": c for c in mesures} | {"nature_min": "nature", "nature_count": "nb_mesures"}
    jour = jour.rename_columns([renommage.get(nom, nom) for nom in jour.column_names])
    jour = jour.select([nom for nom, *_ in SCHEMA_ECO2MIX_JOUR if nom in jour.column_names])
    jour = jour.sort_by([("code_insee_region", "ascending"), ("date", "ascending")])
    cles = jour.group_by(["code_insee_region", "date"]).aggregate([("nb_mesures", "count")])
    if cles.num_rows != jour.num_rows:
        raise Piege(3, "un (région, jour) apparaît plusieurs fois après agrégation")
    nb_max = pc.max(jour["nb_mesures"]).as_py()
    if nb_max is not None and nb_max > 50:  # 48 pas de 30 min, +2 le jour du changement d'heure
        raise Piege(7, f"{nb_max} mesures sur un même jour : l'agrégation n'est pas quotidienne")
    return jour


# ── piège 6 ─────────────────────────────────────────────────────────────────────────────────────
def couverture(table: pa.Table, colonne: str = "date") -> tuple[str, str]:
    """(premier jour, dernier jour) MESURÉS — c'est cela que le catalogue cite, pas la fiche du portail."""
    if table.num_rows == 0:
        raise Piege(6, "table vide : aucune couverture mesurable")
    bornes = pc.min_max(pc.cast(table[colonne], pa.date32()))
    return str(bornes["min"].as_py()), str(bornes["max"].as_py())


# ── chaînes complètes ───────────────────────────────────────────────────────────────────────────
def preparer_eco2mix(table: pa.Table) -> tuple[pa.Table, Rapport]:
    rapport = Rapport(lignes_entree=table.num_rows)
    table, rapport.colonnes_supprimees = supprimer_colonnes_residuelles(table)
    table, rapport.eolien_nd = caster_eolien(table)
    table = filtrer_regions(table)
    table, rapport.doublons_nature = dedoublonner_nature(table)
    rapport.lignes_changeant_de_jour_si_utc = lignes_changeant_de_jour_si_utc(table)
    natures = table.group_by(["nature"]).aggregate([("nature", "count")])
    rapport.natures = dict(zip(natures["nature"].to_pylist(), natures["nature_count"].to_pylist(), strict=True))
    jour = agreger_par_jour(table)
    rapport.couverture = couverture(jour)
    rapport.lignes_sortie = jour.num_rows
    verifier_schema(jour, SCHEMA_ECO2MIX_JOUR)
    return jour, rapport


def preparer_temperature(table: pa.Table) -> tuple[pa.Table, Rapport]:
    rapport = Rapport(lignes_entree=table.num_rows)
    table, rapport.colonnes_supprimees = supprimer_colonnes_residuelles(table)
    # Écart de type constaté le 2026-09-25 : `code_insee_region` est int64 dans l'export température et
    # string dans éCO2mix. Une jointure sur des types différents rend zéro ligne sans dire pourquoi :
    # on aligne ici (texte, code INSEE sur deux chiffres), et `verifier_schema` le garantit.
    table = table.set_column(
        table.column_names.index("code_insee_region"),
        "code_insee_region",
        pc.utf8_lpad(pc.cast(table["code_insee_region"], pa.string()), 2, "0"),
    )
    table = filtrer_regions(table)
    table = table.set_column(table.column_names.index("date"), "date", pc.cast(table["date"], pa.date32()))
    for c in ("tmin", "tmax", "tmoy"):
        table = table.set_column(table.column_names.index(c), c, pc.cast(table[c], pa.float64()))
    table = table.select([nom for nom, *_ in SCHEMA_TEMPERATURE if nom in table.column_names])
    table = table.sort_by([("code_insee_region", "ascending"), ("date", "ascending")])
    cles = table.group_by(["code_insee_region", "date"]).aggregate([("tmoy", "count")])
    if cles.num_rows != table.num_rows:
        raise Piege(7, f"{table.num_rows - cles.num_rows} (région, jour) en double dans les températures")
    rapport.couverture = couverture(table)
    rapport.lignes_sortie = table.num_rows
    verifier_schema(table, SCHEMA_TEMPERATURE)
    return table, rapport


def verifier_schema(table: pa.Table, attendu: list[tuple[str, str, bool, str]]) -> None:
    """Le schéma produit est celui que le catalogue déclare — champ par champ, type par type."""
    obtenu = [(f.name, str(f.type)) for f in table.schema]
    voulu = [(nom, type_) for nom, type_, *_ in attendu]
    if obtenu != voulu:
        raise Piege(5, f"schéma produit {obtenu} ≠ attendu {voulu}")


def partitionner_par_annee(table: pa.Table, colonne: str = "date") -> dict[int, pa.Table]:
    """Découpe par année LOCALE de `date`, après agrégation.

    Les fichiers annuels d'ODRÉ sont découpés sur `date_heure` (UTC) : le fichier 2019 contient la
    première heure locale de 2020 (mesuré : `couverture` 2019-01-01 → 2020-01-01 sur le seul fichier
    2019). Agréger fichier par fichier donnerait deux « 2020-01-01 » (2 mesures d'un côté, 46 de
    l'autre). On agrège donc TOUT puis on repartitionne ici — c'est le piège 3 sous une autre forme."""
    annees = pc.year(pc.cast(table[colonne], pa.date32()))
    resultat: dict[int, pa.Table] = {}
    for an in sorted(set(pc.unique(annees).to_pylist())):
        resultat[int(an)] = table.filter(pc.equal(annees, an))
    if sum(t.num_rows for t in resultat.values()) != table.num_rows:
        raise Piege(3, "le partitionnement par année perd ou duplique des lignes")
    return resultat


def concatener(tables: list[pa.Table]) -> pa.Table:
    """Concatène des fichiers annuels dont les schémas peuvent différer par la nullité (2019 sans
    `stockage_batterie`, colonnes ajoutées plus tard) : unification par nom, promotion des types.

    Une colonne en TEXTE dans un fichier et numérique dans un autre (`eolien` en 2025, piège 2) n'a pas
    de promotion : elle passe en texte partout, et c'est `caster_eolien` qui la rend numérique."""
    en_texte = {f.name for t in tables for f in t.schema if pa.types.is_string(f.type)}
    unifiees = []
    for t in tables:
        for i, f in enumerate(t.schema):
            if f.name in en_texte and not pa.types.is_string(f.type) and not pa.types.is_null(f.type):
                t = t.set_column(i, f.name, pc.cast(t[f.name], pa.string()))
        unifiees.append(t)
    return pa.concat_tables(unifiees, promote_options="permissive")


def en_parquet(table: pa.Table) -> bytes:
    """Octets Parquet (zstd) — déterministes pour une même table et une même version de pyarrow,
    ce qui permet de comparer l'ETag S3 et de ne rien renvoyer quand rien n'a changé."""
    tampon = io.BytesIO()
    pq.write_table(table, tampon, compression="zstd")
    return tampon.getvalue()


def lire_parquet(chemin: Path) -> pa.Table:
    return pq.read_table(chemin)
