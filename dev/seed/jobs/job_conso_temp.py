#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""job_conso_temp — le pipeline de la démo, exécutable HORS de graal (preuve n° 1 du positionnement §5.2).

Lit `raw/eco2mix/` et `raw/temperature/` (Parquet, moyennes quotidiennes par région, déposés par dev/seed),
joint sur (code_insee_region, date), garde les jours complets, agrège par mois et par région, et écrit
`curated/conso_temperature/year=YYYY/data.parquet`.

Aucune dépendance graal : pyarrow seulement (lecture/écriture S3 par pyarrow.fs). Les paramètres non
secrets viennent de l'environnement, comme dans un pod :

  GRAAL_BUCKET            bucket (défaut : energie-demo)
  GRAAL_S3_ENDPOINT       ex. http://localhost:8333 (SeaweedFS de dev/compose.yaml)

Les identifiants S3 (`AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`) viennent du COFFRE de la
plateforme (dette 28, backend/CLAUDE.md), jamais de l'environnement du pod : l'init-container
`pull-secrets-and-files` rappelle l'API avec l'IDENTITÉ du job et dépose un fichier `.properties`
(une ligne `NOM=valeur` par secret déclaré sur `job.secrets`) à
`/workspace/secrets/unseal.properties`, monté sur le même volume que ce script. C'est ce fichier
qu'on lit en premier ; l'environnement reste un REPLI pour lancer ce script à la main, hors pod :

  AWS_ACCESS_KEY_ID=… AWS_SECRET_ACCESS_KEY=… GRAAL_S3_ENDPOINT=http://localhost:8333 python3 job_conso_temp.py
"""

from __future__ import annotations

import os
import sys
import time

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.dataset as ds
import pyarrow.parquet as pq
from pyarrow import fs

BUCKET = os.environ.get("GRAAL_BUCKET", "energie-demo")
ENDPOINT = os.environ.get("GRAAL_S3_ENDPOINT", "http://localhost:8333")
SORTIE = "curated/conso_temperature"

# Déposé par l'init-container `pull-secrets-and-files` (jamais par ce script) : voir le docstring.
FICHIER_SECRETS = os.environ.get("GRAAL_SECRETS_FILE", "/workspace/secrets/unseal.properties")


def _secrets_du_coffre(chemin: str) -> dict[str, str]:
    """Lit un `.properties` `NOM=valeur` (une ligne par secret). Absent (script lancé hors pod, ou
    job sans secret déclaré) : dict vide — ce n'est pas une erreur, seulement un repli qui échoue
    plus loin si l'environnement ne complète pas."""
    valeurs: dict[str, str] = {}
    try:
        with open(chemin, encoding="utf-8") as f:
            for ligne in f:
                ligne = ligne.strip()
                if not ligne or ligne.startswith("#") or "=" not in ligne:
                    continue
                cle, _, valeur = ligne.partition("=")
                valeurs[cle.strip()] = valeur.strip()
    except FileNotFoundError:
        pass
    return valeurs


SECRETS_COFFRE = _secrets_du_coffre(FICHIER_SECRETS)


def _identifiant(cle: str) -> str | None:
    """Le coffre de la plateforme d'abord (dette 28 fermée), l'environnement en repli (script
    lancé à la main, hors pod — voir le docstring du module)."""
    return SECRETS_COFFRE.get(cle) or os.environ.get(cle)


def systeme_fichiers() -> fs.S3FileSystem:
    scheme, _, hote = ENDPOINT.partition("://")
    return fs.S3FileSystem(
        access_key=_identifiant("AWS_ACCESS_KEY_ID"),
        secret_key=_identifiant("AWS_SECRET_ACCESS_KEY"),
        endpoint_override=hote,
        scheme=scheme or "http",
        region="us-east-1",
        allow_bucket_creation=False,
    )


def lire(s3: fs.S3FileSystem, prefixe: str) -> pa.Table:
    # Partition Hive `year=YYYY` : la colonne `year` est ajoutée par le dataset, on ne la garde pas.
    table = ds.dataset(
        f"{BUCKET}/{prefixe}", filesystem=s3, format="parquet", partitioning="hive"
    ).to_table()
    return table.drop_columns([c for c in ("year",) if c in table.column_names])


def main() -> int:
    t0 = time.monotonic()
    s3 = systeme_fichiers()
    eco2mix = lire(s3, "raw/eco2mix")
    temperature = lire(s3, "raw/temperature")
    print(
        f"lu : eco2mix {eco2mix.num_rows} lignes, temperature {temperature.num_rows} lignes",
        flush=True,
    )

    # Jointure sur la clé (région, jour) — `date` est le jour LOCAL, pas dérivé de date_heure UTC.
    jointe = eco2mix.join(
        temperature.select(["code_insee_region", "date", "tmin", "tmax", "tmoy"]),
        keys=["code_insee_region", "date"],
        join_type="inner",
    )
    # Jours complets seulement (48 pas de 30 min ; 46 le jour du passage à l'heure d'été) et température connue.
    complete = jointe.filter(
        pc.and_(pc.greater_equal(jointe["nb_mesures"], 46), pc.is_valid(jointe["tmoy"]))
    )
    print(f"jointure : {jointe.num_rows} lignes, jours complets : {complete.num_rows}", flush=True)

    annee = pc.year(complete["date"])
    mois = pc.month(complete["date"])
    complete = complete.append_column("annee", annee).append_column("mois", mois)
    mensuel = complete.group_by(["code_insee_region", "libelle_region", "annee", "mois"]).aggregate(
        [
            ("consommation", "mean"),
            ("tmoy", "mean"),
            ("tmin", "min"),
            ("tmax", "max"),
            ("date", "count"),
        ]
    )
    mensuel = mensuel.rename_columns(
        {
            "consommation_mean": "consommation_moyenne_mw",
            "tmoy_mean": "temperature_moyenne_c",
            "tmin_min": "temperature_min_c",
            "tmax_max": "temperature_max_c",
            "date_count": "nb_jours",
        }
    ).sort_by([("code_insee_region", "ascending"), ("annee", "ascending"), ("mois", "ascending")])

    ecrits = 0
    for an in sorted(set(mensuel["annee"].to_pylist())):
        part = mensuel.filter(pc.equal(mensuel["annee"], an))
        chemin = f"{BUCKET}/{SORTIE}/year={an}/data.parquet"
        with s3.open_output_stream(chemin) as flux:
            pq.write_table(part, flux, compression="zstd")
        ecrits += part.num_rows
    print(
        f"écrit : {ecrits} lignes (région × mois) sous s3://{BUCKET}/{SORTIE}/ en {time.monotonic() - t0:.1f}s"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
