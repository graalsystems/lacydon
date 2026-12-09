"""graal : le catalogue Iceberg `graal` du locataire, par le NOM des tables (lot 0, volet moteurs).

Écrit par le gabarit `catalog.python.sh.ftl` dans /tmp/graal-catalog/python/graal/__init__.py, mis sur
PYTHONPATH, dans chaque run python, dask, ray, dbt et notebook. Aucun chemin S3, aucune clé : la
configuration vient de secrets/iceberg.json (sous le workspace du run), posé par l'init-container
`pull-secrets-and-files` (jeton DU RUN, façade REST de graal-api, signature S3 déportée — ADR 0029).

    import graal
    df = graal.read_table("ventes")                    # pandas ; "schema.table" ou "graal.schema.table" aussi
    graal.write_table(df, "ventes_agregees")           # crée la table au premier appel (append par défaut)
    ddf = graal.read_table_dask("ventes")              # dask.dataframe : une partition par fichier de données
    table = graal.load_table("ventes")                 # pyiceberg Table (scan, historique, to_duckdb, to_ray…)
    catalog = graal.catalog()                          # pyiceberg Catalog

Le module ne connaît ni l'adresse ni l'authentification du catalogue : il passe à pyiceberg les
`properties` de iceberg.json telles quelles. Changer de serveur de catalogue (REST standard, OAuth2)
ne change que l'init-container. Il est STATIQUE : aucune donnée d'un job n'y est interpolée.

Runs longs (#447, 2026-10-29) : un catalogue à identifiants VENDUS (Polaris) les donne pour une durée
bornée (STS, 1 h sur dev) et pyiceberg les garde dans le FileIO de la table chargée. `read_*` rechargent
la table à chaque appel, et les workers dask renouvellent leur FileIO toutes les 30 min
(`REFRESH_SECONDS`). Une table tenue par le code du job (`load_table`) se recharge avant chaque lecture
quand le run dépasse l'heure : sinon ACCESS_DENIED au premier GetObject après l'expiration. Une seule
lecture de plus d'une heure n'est pas couverte.
"""

from __future__ import annotations

import functools
import json
import os
import time

CONFIG = "/workspace/secrets/iceberg.json"
CATALOG_NAME = "graal"
# Âge maximal du FileIO d'un worker dask : la moitié de la durée des identifiants vendus (1 h sur dev).
REFRESH_SECONDS = 1800

__all__ = [
    "CatalogUnavailable",
    "catalog",
    "config",
    "identifier",
    "load_table",
    "namespace",
    "read_arrow",
    "read_table",
    "read_table_dask",
    "write_table",
]


class CatalogUnavailable(RuntimeError):
    """Le run n'a pas de catalogue : identité sans droit `/catalog/read`, ou façade Iceberg coupée."""


def config() -> dict:
    """La configuration du catalogue, relue à chaque appel (le fichier ne change pas pendant le run)."""
    path = os.environ.get("GRAAL_CATALOG_CONFIG") or CONFIG
    if not os.path.isfile(path):
        raise CatalogUnavailable(
            f"catalogue Iceberg graal indisponible pour ce run : {path} absent (l'identité du job n'a pas "
            "le droit /catalog/read sur le locataire, ou la façade Iceberg de graal-api est coupée)"
        )
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def _properties(cfg: dict) -> dict:
    properties = cfg.get("properties")
    if properties is None:  # iceberg.json d'avant le lot 0 : uri et jeton seulement
        properties = {"type": "rest", "uri": cfg["uri"], "token": cfg["token"]}
    return dict(properties)


def namespace(cfg: dict | None = None) -> str:
    """Le namespace par défaut : le schéma du locataire (`t_<locataire>`)."""
    return (cfg or config()).get("namespace") or "default"


def catalog():
    """Le catalogue pyiceberg `graal`, construit des seules propriétés de iceberg.json."""
    from pyiceberg.catalog import load_catalog

    cfg = config()
    return load_catalog(cfg.get("catalog") or CATALOG_NAME, **_properties(cfg))


def identifier(name, cfg: dict | None = None) -> tuple:
    """`table` → (namespace du locataire, table) ; `schema.table` tel quel ; `graal.schema.table` sans le
    nom du catalogue. Un tuple est rendu tel quel."""
    if isinstance(name, (tuple, list)):
        return tuple(name)
    cfg = cfg or config()
    parts = [part for part in str(name).split(".") if part]
    if not parts:
        raise ValueError("nom de table vide")
    if len(parts) >= 3 and parts[0] == (cfg.get("catalog") or CATALOG_NAME):
        parts = parts[1:]
    if len(parts) == 1:
        return (namespace(cfg), parts[0])
    return tuple(parts)


def load_table(name):
    """La table pyiceberg. Ses identifiants S3 vendus expirent (1 h sur dev) : la recharger avant une
    lecture si elle a été chargée il y a plus d'une demi-heure."""
    cfg = config()
    return catalog().load_table(identifier(name, cfg))


def _scan(name, columns=None, row_filter=None, snapshot_id=None, limit=None, case_sensitive=True):
    from pyiceberg.expressions import AlwaysTrue

    table = load_table(name)
    scan = table.scan(
        row_filter=AlwaysTrue() if row_filter is None else row_filter,
        selected_fields=tuple(columns) if columns else ("*",),
        snapshot_id=snapshot_id,
        limit=limit,
        case_sensitive=case_sensitive,
    )
    return table, scan


def read_arrow(name, columns=None, row_filter=None, snapshot_id=None, limit=None):
    """La table (ou sa projection) en pyarrow.Table. `row_filter` : expression pyiceberg ou chaîne
    (`"montant > 100"`)."""
    return _scan(name, columns, row_filter, snapshot_id, limit)[1].to_arrow()


def read_table(name, columns=None, row_filter=None, snapshot_id=None, limit=None):
    """La table en pandas.DataFrame, dans CE processus (fichiers de suppression positionnels appliqués
    par pyiceberg)."""
    return _scan(name, columns, row_filter, snapshot_id, limit)[1].to_pandas()


def _arrow(data):
    """Une trame pandas ou une table pyarrow, aux types qu'Iceberg accepte (une colonne entièrement
    nulle n'a pas de type Iceberg : elle devient du texte)."""
    import pyarrow as pa

    if not isinstance(data, pa.Table):
        data = pa.Table.from_pandas(data, preserve_index=False)
    columns = []
    for field, column in zip(data.schema, data.columns):
        if pa.types.is_null(field.type):
            column = column.cast(pa.string())
        columns.append(column)
    return pa.Table.from_arrays(columns, names=data.column_names)


def _align(arrow, table):
    """Colonnes et types de la table existante ; une colonne absente des données y est nulle, une
    colonne inconnue de la table est REFUSÉE (pas de perte silencieuse)."""
    import pyarrow as pa

    target = table.schema().as_arrow()
    unknown = [name for name in arrow.column_names if name not in target.names]
    if unknown:
        raise ValueError(
            f"colonnes absentes de la table {'.'.join(table.name())} : {', '.join(unknown)} "
            "(faire évoluer le schéma d'abord : table.update_schema())"
        )
    columns = []
    for field in target:
        if field.name in arrow.column_names:
            column = arrow.column(field.name)
            if column.type != field.type:
                column = column.cast(field.type)
        else:
            column = pa.nulls(len(arrow), type=field.type)
        columns.append(column)
    return pa.Table.from_arrays(columns, schema=target)


def write_table(data, name, mode="append", create=True):
    """Écrit une trame pandas ou une table pyarrow : `append` (défaut) ou `overwrite`. La table est
    créée au premier appel depuis le schéma des données (`create=False` : elle doit exister). Rend la
    table pyiceberg relue."""
    if mode not in ("append", "overwrite"):
        raise ValueError(f"mode {mode!r} : append ou overwrite")
    cfg = config()
    cat = catalog()
    ident = identifier(name, cfg)
    arrow = _arrow(data)
    if create:
        try:
            cat.create_namespace_if_not_exists(ident[:-1])
        except Exception:  # la façade n'ouvre que le namespace du locataire, qu'elle crée elle-même
            pass
        table = cat.create_table_if_not_exists(ident, schema=arrow.schema)
    else:
        table = cat.load_table(ident)
    rows = _align(arrow, table)
    if mode == "append":
        table.append(rows)
    else:
        table.overwrite(rows)
    return cat.load_table(ident)


# ── Dask : une partition par fichier de données, lue PAR LE WORKER ──────────────────────────────────


@functools.lru_cache(maxsize=32)
def _worker_io(ident, location, period):
    """Sur le worker : le FileIO de la table (signature S3 déportée), reconstruit par le worker LUI-MÊME
    depuis le catalogue, donc depuis iceberg.json (le fichier 0600 du pod, hérité par GRAAL_CATALOG_CONFIG).
    Une fois par table, par processus et par `period` (tranche de REFRESH_SECONDS) : des identifiants vendus
    expirent, un FileIO gardé pour toute la vie du worker finissait en ACCESS_DENIED (#447). Les propriétés du FileIO du client (`table.io.properties`)
    portent le jeton du run (et, sur un catalogue à vended credentials, des clés S3) : elles ne
    voyagent JAMAIS dans le graphe de tâches, que dask sérialise vers le scheduler et les workers."""
    return catalog().load_table(ident).io


def _read_task(task, ident, metadata, projected_schema, row_filter, case_sensitive, target):
    """Sur le worker : le seul fichier de cette partition, lu avec le FileIO du worker."""
    from pyiceberg.io.pyarrow import ArrowScan

    io = _worker_io(tuple(ident), metadata.location, int(time.time() // REFRESH_SECONDS))
    arrow = ArrowScan(metadata, io, projected_schema, row_filter, case_sensitive).to_table([task])
    return arrow.cast(target).to_pandas()


def read_table_dask(name, columns=None, row_filter=None, snapshot_id=None, case_sensitive=True):
    """La table en dask.dataframe DISTRIBUÉ : `plan_files()` sur le client, puis chaque worker lit ses
    fichiers lui-même (aucune donnée ne transite par le client), avec un FileIO qu'il construit depuis le
    catalogue du run (le jeton ne passe pas par le graphe de tâches). Une table qui porte des fichiers de
    suppression (merge-on-read) est REFUSÉE : `read_table` (pandas, un processus) les applique."""
    import dask.dataframe as dd
    table, scan = _scan(name, columns, row_filter, snapshot_id, None, case_sensitive)
    tasks = list(scan.plan_files())
    with_deletes = [task.file.file_path for task in tasks if task.delete_files]
    if with_deletes:
        raise NotImplementedError(
            f"read_table_dask : la table {'.'.join(table.name())} porte des fichiers de suppression "
            f"({len(with_deletes)} fichier(s) de données concerné(s)) ; lecture distribuée non gérée — "
            "graal.read_table() les applique, ou compacter la table d'abord"
        )
    projected = scan.projection()
    target = projected.as_arrow()
    meta = target.empty_table().to_pandas()
    if not tasks:
        return dd.from_pandas(meta, npartitions=1)
    return dd.from_map(
        _read_task,
        tasks,
        # Ni FileIO ni ses propriétés (jeton du run) : seulement le nom de la table, relue par le worker.
        args=[tuple(table.name()), table.metadata, projected, scan.row_filter, case_sensitive, target],
        meta=meta,
        label="graal-iceberg",
        enforce_metadata=False,
    )
