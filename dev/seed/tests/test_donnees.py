# SPDX-License-Identifier: Apache-2.0
"""Les sept pièges du jeu de données, un test chacun — sur des tables synthétiques, sans réseau.

Chaque test construit le piège tel qu'il est constaté sur ODRÉ (docs/strategie/scenario-demo-v0.md §1),
vérifie que la fonction le neutralise, ET que l'assertion `Piege` se déclenche quand il ne l'est pas :
un contrôle qui ne peut pas échouer ne prouve rien.
"""

from __future__ import annotations

import datetime as dt

import pyarrow as pa
import pyarrow.compute as pc
import pytest

from graal_seed import donnees as d


def _table_eco2mix(lignes: list[dict]) -> pa.Table:
    """Table au format de l'export ODRÉ : date/heure texte, date_heure UTC, eolien texte."""
    colonnes = {
        "code_insee_region": pa.array([r["code"] for r in lignes], pa.string()),
        "libelle_region": pa.array([d.REGIONS.get(r["code"], "Autre") for r in lignes], pa.string()),
        "nature": pa.array([r.get("nature", d.NATURE_DEFINITIVE) for r in lignes], pa.string()),
        "date": pa.array([r["date"] for r in lignes], pa.string()),
        "heure": pa.array([r["heure"] for r in lignes], pa.string()),
        "date_heure": pa.array([r["utc"] for r in lignes], pa.timestamp("ms", tz="UTC")),
        "consommation": pa.array([r.get("conso", 100) for r in lignes], pa.int64()),
        "eolien": pa.array([r.get("eolien", "10") for r in lignes], pa.string()),
    }
    for mesure in d.COLONNES_MESURE:
        colonnes.setdefault(mesure, pa.array([1] * len(lignes), pa.int64()))
    return pa.table(colonnes)


def _ligne(code: str, date: str, heure: str, utc: dt.datetime, **extra) -> dict:
    return {"code": code, "date": date, "heure": heure, "utc": utc, **extra}


UTC = dt.UTC


# ── piège 1 : CSV `;` + BOM ─────────────────────────────────────────────────────────────────────
def test_piege_1_csv_bom_et_point_virgule():
    csv = "﻿code_insee_region;libelle_region;eolien\n53;Bretagne;ND\n11;Île-de-France;42\n".encode()
    table = d.lire_csv_brut(csv)
    assert table.column_names == ["code_insee_region", "libelle_region", "eolien"]
    assert table["eolien"].to_pylist() == ["ND", "42"]  # ND reste du texte : c'est le piège 2 qui le traite
    assert pa.types.is_string(table.schema.field("eolien").type)


def test_piege_1_sans_separateur_correct_le_piege_se_declenche():
    csv = b"code_insee_region,libelle_region\n53,Bretagne\n"  # virgule : une seule colonne en `;`
    with pytest.raises(d.Piege) as info:
        d.lire_csv_brut(csv)
    assert info.value.numero == 1


# ── piège 2 : eolien texte avec ND ──────────────────────────────────────────────────────────────
def test_piege_2_eolien_nd_devient_nul_et_le_reste_est_conserve():
    table = _table_eco2mix(
        [
            _ligne("53", "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC), eolien="ND"),
            _ligne("53", "2019-01-01", "00:30", dt.datetime(2018, 12, 31, 23, 30, tzinfo=UTC), eolien="149"),
            _ligne("53", "2019-01-01", "01:00", dt.datetime(2019, 1, 1, 0, 0, tzinfo=UTC), eolien=None),
        ]
    )
    castee, nd = d.caster_eolien(table)
    assert nd == 1
    assert pa.types.is_int64(castee.schema.field("eolien").type)
    assert castee["eolien"].to_pylist() == [None, 149, None]


def test_piege_2_deja_numerique_est_laisse_tel_quel():
    table = pa.table({"eolien": pa.array([1, 2], pa.int64())})
    castee, nd = d.caster_eolien(table)
    assert nd == 0 and castee["eolien"].to_pylist() == [1, 2]


def test_piege_2_tiret_comme_nd_et_annee_entiere_en_texte():
    # Fichier 2025 d'ODRÉ (2026-11-08) : `eolien` en texte, `-` pour l'absence ; 2024 en entiers.
    texte = pa.table({"eolien": pa.array(["12", "-", "ND"], pa.string()), "conso": pa.array([1, 2, 3], pa.int64())})
    entiers = pa.table({"eolien": pa.array([7, None], pa.int64()), "conso": pa.array([4, 5], pa.int64())})
    concat = d.concatener([entiers, texte])
    assert pa.types.is_string(concat.schema.field("eolien").type)
    assert pa.types.is_int64(concat.schema.field("conso").type)  # une colonne sans conflit garde son type
    castee, nd = d.caster_eolien(concat)
    assert nd == 2
    assert castee["eolien"].to_pylist() == [7, None, 12, None, None]


def test_piege_2_une_valeur_inconnue_declenche_le_piege():
    table = pa.table({"eolien": pa.array(["12", "n/a"], pa.string())})
    with pytest.raises((d.Piege, pa.ArrowInvalid)):
        d.caster_eolien(table)


# ── piège 3 : date_heure UTC vs date locale ─────────────────────────────────────────────────────
def test_piege_3_le_jour_vient_de_date_locale_pas_de_date_heure_utc():
    # 2019-01-01 00:00 local (CET) = 2018-12-31T23:00Z : agréger sur l'UTC mettrait cette ligne au 31/12.
    lignes = [
        _ligne("53", "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC), conso=100),
        _ligne("53", "2019-01-01", "00:30", dt.datetime(2018, 12, 31, 23, 30, tzinfo=UTC), conso=300),
        _ligne("53", "2019-01-02", "00:00", dt.datetime(2019, 1, 1, 23, 0, tzinfo=UTC), conso=500),
    ]
    table, _ = d.caster_eolien(_table_eco2mix(lignes))
    assert d.lignes_changeant_de_jour_si_utc(table) == 3  # le piège est réel sur ces trois lignes
    jour = d.agreger_par_jour(table)
    assert jour["date"].to_pylist() == [dt.date(2019, 1, 1), dt.date(2019, 1, 2)]
    assert jour["consommation"].to_pylist() == [200.0, 500.0]
    assert jour["nb_mesures"].to_pylist() == [2, 1]


# ── piège 4 : nature définitives / consolidées ──────────────────────────────────────────────────
def test_piege_4_definitives_gagnent_sur_consolidees_et_les_doublons_disparaissent():
    t0 = dt.datetime(2025, 6, 1, 10, 0, tzinfo=UTC)
    lignes = [
        _ligne("53", "2025-06-01", "12:00", t0, nature=d.NATURE_CONSOLIDEE, conso=999),
        _ligne("53", "2025-06-01", "12:00", t0, nature=d.NATURE_DEFINITIVE, conso=100),
        _ligne("11", "2025-06-01", "12:00", t0, nature=d.NATURE_CONSOLIDEE, conso=50),
    ]
    table, doublons = d.dedoublonner_nature(_table_eco2mix(lignes))
    assert doublons == 1
    assert table.num_rows == 2
    bretagne = table.filter(pc.equal(table["code_insee_region"], "53"))
    assert bretagne["nature"].to_pylist() == [d.NATURE_DEFINITIVE]
    assert bretagne["consommation"].to_pylist() == [100]


# ── piège 5 : column_30 ─────────────────────────────────────────────────────────────────────────
def test_piege_5_column_30_est_retiree():
    table = pa.table({"code_insee_region": ["53"], "column_30": pa.array([None], pa.string())})
    nettoyee, retirees = d.supprimer_colonnes_residuelles(table)
    assert retirees == ["column_30"]
    assert nettoyee.column_names == ["code_insee_region"]


def test_piege_5_schema_produit_egal_schema_declare():
    lignes = [_ligne(code, "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC)) for code in d.REGIONS]
    table = _table_eco2mix(lignes)
    jour, _ = d.preparer_eco2mix(table)
    assert [(f.name, str(f.type)) for f in jour.schema] == [
        (n, t) for n, t, *_ in d.SCHEMA_ECO2MIX_JOUR if n in jour.column_names
    ]
    with pytest.raises(d.Piege) as info:
        d.verifier_schema(jour.drop_columns(["nb_mesures"]), d.SCHEMA_ECO2MIX_JOUR)
    assert info.value.numero == 5


# ── piège 6 : couverture mesurée, pas la fiche du portail ──────────────────────────────────────
def test_piege_6_couverture_mesuree():
    table = pa.table({"date": pa.array(["2019-03-04", "2013-01-01", "2026-06-30"], pa.string())})
    assert d.couverture(table) == ("2013-01-01", "2026-06-30")
    with pytest.raises(d.Piege) as info:
        d.couverture(table.slice(0, 0))
    assert info.value.numero == 6


# ── piège 7 : 4 régions, moyenne quotidienne ────────────────────────────────────────────────────
def test_piege_7_quatre_regions_et_pas_plus():
    lignes = [
        _ligne(code, "2019-01-01", "12:00", dt.datetime(2019, 1, 1, 11, 0, tzinfo=UTC))
        for code in [*d.REGIONS, "84", "93"]
    ]
    filtree = d.filtrer_regions(_table_eco2mix(lignes))
    assert set(filtree["code_insee_region"].to_pylist()) == set(d.REGIONS)
    with pytest.raises(d.Piege) as info:  # une région manque : le seed refuse plutôt que de servir 3 régions
        d.filtrer_regions(_table_eco2mix(lignes[:2]))
    assert info.value.numero == 7


def test_piege_7_agregation_refuse_un_pas_infra_quotidien_qui_ne_serait_pas_agrege():
    # 60 mesures sur un même jour : impossible pour un pas de 30 min (48, +2 au changement d'heure).
    base = dt.datetime(2019, 1, 1, 0, 0, tzinfo=UTC)
    lignes = [
        _ligne("53", "2019-01-01", f"{i // 2:02d}:{30 * (i % 2):02d}", base + dt.timedelta(minutes=30 * i))
        for i in range(48)
    ]
    table, _ = d.caster_eolien(_table_eco2mix(lignes))
    jour = d.agreger_par_jour(table)
    assert jour.num_rows == 1 and jour["nb_mesures"].to_pylist() == [48]
    trop = _table_eco2mix(
        lignes + [_ligne("53", "2019-01-01", "99:99", base + dt.timedelta(minutes=30 * i)) for i in range(48, 60)]
    )
    trop, _ = d.caster_eolien(trop)
    with pytest.raises(d.Piege) as info:
        d.agreger_par_jour(trop)
    assert info.value.numero == 7


def test_temperature_preparee_et_cle_de_jointure_alignee():
    # Dans l'export ODRÉ, code_insee_region est int64 côté températures et string côté éCO2mix.
    table = pa.table(
        {
            "id": ["a", "b", "c", "d", "e"],
            "date": ["2019-01-01"] * 5,
            "code_insee_region": pa.array([int(c) for c in [*d.REGIONS, "94"]], pa.int64()),
            "region": [*d.REGIONS.values(), "Corse"],
            "tmin": [1.0, 2.0, 3.0, 4.0, 5.0],
            "tmax": [5.0, 6.0, 7.0, 8.0, 9.0],
            "tmoy": [3.0, 4.0, 5.0, 6.0, 7.0],
        }
    )
    prep, rapport = d.preparer_temperature(table)
    assert prep.num_rows == 4 and rapport.couverture == ("2019-01-01", "2019-01-01")
    assert str(prep.schema.field("date").type) == "date32[day]"
    assert prep["code_insee_region"].to_pylist() == sorted(d.REGIONS)  # string, sur deux chiffres


def test_piege_3_partition_par_annee_locale():
    # 2019-12-31T23:00Z est le 2020-01-01 00:00 local : il doit finir dans year=2020, pas 2019.
    lignes = [
        _ligne(code, date, heure, utc)
        for code in d.REGIONS
        for date, heure, utc in [
            ("2019-12-31", "23:30", dt.datetime(2019, 12, 31, 22, 30, tzinfo=UTC)),
            ("2020-01-01", "00:00", dt.datetime(2019, 12, 31, 23, 0, tzinfo=UTC)),
        ]
    ]
    jour, _ = d.preparer_eco2mix(_table_eco2mix(lignes))
    parts = d.partitionner_par_annee(jour)
    assert sorted(parts) == [2019, 2020]
    assert parts[2020]["date"].to_pylist() == [dt.date(2020, 1, 1)] * len(d.REGIONS)


def test_parquet_deterministe():
    table = pa.table({"a": [1, 2, 3]})
    assert d.en_parquet(table) == d.en_parquet(table)
