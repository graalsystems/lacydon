# SPDX-License-Identifier: Apache-2.0
"""Bibliothèques SAS → stockage de graal (docs/adr/0052-programmes-sas-sans-licence.md §3).

| LIBNAME | Cible |
|---|---|
| WORK (défaut) | mémoire du run |
| ``libname x "chemin";`` (BASE, V9) | répertoire : lecture ``.sas7bdat`` / ``.xpt`` / ``.parquet``, écriture Parquet |
| ``libname x s3 "s3://bucket/préfixe" [accesskey= secretkey= endpoint= region=];`` | idem sur S3 (s3fs) |
| ``libname x iceberg [namespace="…"];`` | catalogue Iceberg du locataire par la façade REST de graal-api (ADR 0029) |
| ``libname x postgres server= port= database= schema= user= password=;`` | PostgreSQL (psycopg2) |
| ``libname x jdbc url="jdbc:postgresql://…" user= password=;`` | idem, URL JDBC PostgreSQL seulement |

Un identifiant n'est JAMAIS un littéral du programme : ``password=`` (et ``secretkey=``) n'acceptent
qu'une référence ``"${secret:<nom>}"``, résolue dans ``/workspace/secrets/unseal.properties`` (les
secrets du job, livrés par graal) — c'est la leçon du legacy, qui recopiait le mot de passe en clair.
"""

import io
import json
import os
import re

import pandas as pd

from .errors import SasError, Unsupported
from .table import Column, Table

META_KEY = b"graal.sas"
SECRET_RE = re.compile(r"^\$\{secret:([A-Za-z0-9_.\-]+)\}$")


def resolve_secret(value, what, session):
    v = (value or "").strip()
    m = SECRET_RE.match(v)
    if not m:
        raise SasError(f"{what} : un identifiant ne s'écrit jamais en clair dans le programme ; "
                       f"utiliser \"${{secret:<nom>}}\" (secret du job)")
    name = m.group(1)
    secrets = session.job_secrets()
    if name not in secrets:
        raise SasError(f"{what} : le secret « {name} » n'est pas attaché au job")
    return secrets[name]


def _meta_json(table):
    return json.dumps({"label": table.label, "columns": [
        {"name": c.name, "type": c.type, "length": c.length, "format": c.format, "informat": c.informat,
         "label": c.label} for c in table.columns]})


def _meta_from_json(raw):
    try:
        d = json.loads(raw)
    except (TypeError, ValueError):
        return None, None
    cols = {c["name"].upper(): Column(c["name"], c["type"], c["length"], c.get("format"), c.get("informat"),
                                      c.get("label")) for c in d.get("columns", [])}
    return cols, d.get("label")


# Une date SAS compte les jours depuis le 1960-01-01, un datetime les secondes ; Arrow (et donc Parquet,
# Iceberg, Trino) part du 1970-01-01.
SAS_EPOCH_DAYS = 3653
SAS_EPOCH_SECONDS = SAS_EPOCH_DAYS * 86400


def _temporal(fmt):
    """« date », « datetime » ou None selon le format SAS de la colonne (formats natifs seulement)."""
    from . import formats as F
    if not fmt:
        return None
    try:
        spec = F.parse_spec(fmt)
    except SasError:
        return None
    if spec.is_char or F.CATALOG.get(spec.name):
        return None
    if spec.name in F.DATE_FORMATS:
        return "date"
    if spec.name in F.DATETIME_FORMATS:
        return "datetime"
    return None


def _numeric_array(c, s):
    """Une colonne numérique : en date32 ou timestamp quand son format le dit (lisible comme une date par
    Trino, Spark et le catalogue), en float64 sinon — ou si une valeur ne tient pas dans le type."""
    import numpy as np
    import pyarrow as pa
    values = s.astype("float64").to_numpy()
    missing = np.isnan(values)
    kind = _temporal(c.format)
    if kind == "date":
        days = np.where(missing, 0, np.floor(values) - SAS_EPOCH_DAYS)
        if np.all(np.abs(days) < 2**31):
            return pa.array(days.astype("int32"), mask=missing).cast(pa.date32())
    elif kind == "datetime":
        micros = np.where(missing, 0, np.round((values - SAS_EPOCH_SECONDS) * 1_000_000))
        if np.all(np.abs(micros) < 2**63):
            return pa.array(micros.astype("int64"), mask=missing).cast(pa.timestamp("us"))
    return pa.array(values, type=pa.float64(), from_pandas=True)


def to_arrow(table):
    import pyarrow as pa
    arrays = []
    names = []
    for c in table.columns:
        s = table.df[c.name]
        if c.is_char:
            arrays.append(pa.array([("" if v is None else str(v)) for v in s], type=pa.string()))
        else:
            arrays.append(_numeric_array(c, s))
        names.append(c.name)
    at = pa.Table.from_arrays(arrays, names=names)
    return at.replace_schema_metadata({META_KEY: _meta_json(table).encode()})


def _iceberg_columns(schema):
    """(nom, type Iceberg) des colonnes qu'écrit to_arrow, pour reconnaître une table au schéma changé."""
    import pyarrow as pa
    kinds = []
    for field in schema:
        if pa.types.is_date32(field.type):
            kind = "date"
        elif pa.types.is_timestamp(field.type):
            kind = "timestamp"
        elif pa.types.is_floating(field.type):
            kind = "double"
        else:
            kind = "string"
        kinds.append((field.name, kind))
    return kinds


def _sas_numbers(at):
    """L'inverse de _numeric_array : date32 → jours SAS, timestamp → secondes SAS (float64)."""
    import pyarrow as pa
    import pyarrow.compute as pc
    columns = []
    for field, column in zip(at.schema, at.columns):
        if pa.types.is_date32(field.type):
            days = pc.cast(column, pa.int32()).cast(pa.float64())
            column = pc.add(days, float(SAS_EPOCH_DAYS))
        elif pa.types.is_timestamp(field.type) and field.type.tz is None:
            micros = pc.cast(pc.cast(column, pa.timestamp("us")), pa.int64()).cast(pa.float64())
            column = pc.add(pc.divide(micros, 1_000_000.0), float(SAS_EPOCH_SECONDS))
        columns.append(column)
    return pa.Table.from_arrays(columns, names=at.column_names).replace_schema_metadata(at.schema.metadata)


def from_arrow(at):
    meta = (at.schema.metadata or {}).get(META_KEY)
    metas, label = _meta_from_json(meta) if meta else (None, None)
    # Une table écrite par graal-sas garde le format de chaque colonne : ses dates reviennent en nombres SAS.
    # Une table d'un autre moteur (sans ces métadonnées) passe par from_dataframe, qui sait lire un datetime.
    if metas:
        at = _sas_numbers(at)
    df = at.to_pandas(date_as_object=False)
    t = Table.from_dataframe(df, metas)
    t.label = label
    return t


def read_sas7bdat(fileobj_or_path, log=None, name=""):
    from pandas.io.sas.sas7bdat import SAS7BDATReader
    r = SAS7BDATReader(fileobj_or_path, convert_dates=False, blank_missing=True, encoding=None)
    try:
        df = r.read()
        enc = getattr(r, "inferred_encoding", None) or "latin-1"
        if enc.startswith("unknown"):
            enc = "latin-1"
        cols = []
        from . import formats as F
        out = {}
        for c in r.columns:
            cname = c.name if isinstance(c.name, str) else c.name.decode(enc, "replace")
            label = c.label if isinstance(c.label, str) else c.label.decode(enc, "replace")
            fmt = c.format if isinstance(c.format, str) else c.format.decode(enc, "replace")
            is_char = c.ctype in (b"s", "s")
            s = df[cname] if cname in df.columns else df.iloc[:, len(cols)]
            if is_char:
                vals = [("" if v is None or (isinstance(v, float) and v != v) else
                         (v.decode(enc, "replace") if isinstance(v, bytes) else str(v)).rstrip(" ")) for v in s]
                out[cname] = pd.Series(vals, dtype=object)
            else:
                out[cname] = pd.to_numeric(s, errors="coerce").astype("float64")
            fspec = None
            if fmt and fmt.strip() not in ("", "$", "BEST"):
                cand = fmt.strip().upper() + ("" if fmt.strip().endswith(".") else ".")
                if F.known_format(cand):
                    fspec = cand
                elif log is not None:
                    log.warning(f"{name} : le format {fmt.strip()} de la colonne {cname} n'est pas pris en charge ; "
                                "il est ignoré à l'affichage.")
            cols.append(Column(cname, "C" if is_char else "N", int(c.length) if is_char else 8, fspec, None,
                               label or None))
        frame = pd.DataFrame(out, columns=[c.name for c in cols])
        return Table(cols, frame)
    finally:
        r.close()


class Library:
    engine = "?"

    def __init__(self, name):
        self.name = name.upper()

    def get(self, member):
        raise NotImplementedError

    def put(self, member, table):
        raise NotImplementedError

    def exists(self, member):
        raise NotImplementedError

    def delete(self, member):
        raise NotImplementedError

    def members(self):
        return []

    def describe(self):
        return self.engine


class WorkLibrary(Library):
    engine = "WORK"

    def __init__(self, name="WORK"):
        super().__init__(name)
        self.tables = {}
        self.order = []

    def get(self, member):
        t = self.tables.get(member.upper())
        if t is None:
            raise SasError(f"La table {self.name}.{member.upper()} n'existe pas.")
        return t

    def put(self, member, table):
        m = member.upper()
        if m not in self.tables:
            self.order.append(m)
        self.tables[m] = table

    def exists(self, member):
        return member.upper() in self.tables

    def delete(self, member):
        m = member.upper()
        self.tables.pop(m, None)
        if m in self.order:
            self.order.remove(m)

    def members(self):
        return list(self.order)


class ConcatLibrary(Library):
    """``LIBNAME x (a b …)`` : bibliothèques déjà affectées, lues dans l'ordre (la première qui a la table) ;
    une table écrite va dans la première, comme SAS."""
    engine = "CONCAT"

    def __init__(self, name, libs):
        super().__init__(name)
        self.libs = libs

    def _holder(self, member):
        return next((lib for lib in self.libs if lib.exists(member)), None)

    def get(self, member):
        lib = self._holder(member)
        if lib is None:
            raise SasError(f"La table {self.name}.{member.upper()} n'existe pas.")
        return lib.get(member)

    def put(self, member, table):
        self.libs[0].put(member, table)

    def exists(self, member):
        return self._holder(member) is not None

    def delete(self, member):
        lib = self._holder(member)
        if lib is not None:
            lib.delete(member)

    def members(self):
        seen = []
        for lib in self.libs:
            seen.extend(m for m in lib.members() if m not in seen)
        return seen

    def describe(self):
        return "CONCAT (" + " ".join(lib.name for lib in self.libs) + ")"


class FsLibrary(Library):
    """Un répertoire, local ou S3 (fsspec)."""

    engine = "BASE"

    def __init__(self, name, path, fs=None, readonly=False, log=None):
        super().__init__(name)
        self.path = path.rstrip("/")
        self.fs = fs
        self.readonly = readonly
        self.log = log
        if fs is None:
            if not os.path.isdir(self.path):
                raise SasError(f"LIBNAME {self.name} : le répertoire « {path} » n'existe pas.")

    def _join(self, f):
        return f"{self.path}/{f}"

    def _list(self):
        if self.fs is None:
            return os.listdir(self.path)
        try:
            return [p.rsplit("/", 1)[-1] for p in self.fs.ls(self.path, detail=False)]
        except FileNotFoundError:
            return []

    def _find(self, member):
        m = member.lower()
        for f in self._list():
            base, _, ext = f.rpartition(".")
            if base.lower() == m and ext.lower() in ("parquet", "sas7bdat", "xpt"):
                return f, ext.lower()
        return None, None

    def _open(self, f, mode="rb"):
        if self.fs is None:
            return open(self._join(f), mode)
        return self.fs.open(self._join(f), mode)

    def get(self, member):
        f, ext = self._find(member)
        if f is None:
            raise SasError(f"La table {self.name}.{member.upper()} n'existe pas ({self.path}).")
        if ext == "parquet":
            import pyarrow.parquet as pq
            with self._open(f) as fh:
                at = pq.read_table(fh)
            return from_arrow(at)
        if ext == "sas7bdat":
            if self.fs is None:
                return read_sas7bdat(self._join(f), self.log, f"{self.name}.{member.upper()}")
            with self._open(f) as fh:
                data = io.BytesIO(fh.read())
            return read_sas7bdat(data, self.log, f"{self.name}.{member.upper()}")
        with self._open(f) as fh:
            df = pd.read_sas(io.BytesIO(fh.read()), format="xport", encoding="latin-1")
        return Table.from_dataframe(df)

    def put(self, member, table):
        if self.readonly:
            raise SasError(f"La bibliothèque {self.name} est en lecture seule.")
        import pyarrow.parquet as pq
        f, ext = self._find(member)
        if f is not None and ext != "parquet":
            raise SasError(f"{self.name}.{member.upper()} existe en .{ext} : graal-sas n'écrit que du Parquet "
                           f"(écrire sous un autre nom).")
        at = to_arrow(table)
        target = f"{member.lower()}.parquet"
        if self.fs is None:
            pq.write_table(at, self._join(target))
        else:
            with self.fs.open(self._join(target), "wb") as fh:
                pq.write_table(at, fh)

    def exists(self, member):
        return self._find(member)[0] is not None

    def delete(self, member):
        f, ext = self._find(member)
        if f is None:
            return
        if self.fs is None:
            os.remove(self._join(f))
        else:
            self.fs.rm(self._join(f))

    def members(self):
        out = []
        for f in sorted(self._list()):
            base, _, ext = f.rpartition(".")
            if ext.lower() in ("parquet", "sas7bdat", "xpt"):
                out.append(base.upper())
        return out


class IcebergLibrary(Library):
    """Le catalogue Iceberg du locataire et le jeton de run (ADR 0029, ADR 0087) : `properties` de
    iceberg.json — la façade REST de graal-api en mode jdbc (signature S3 déportée), Polaris en mode rest
    (identifiants S3 vendus par table). Aucune clé S3 de l'entrepôt dans le run."""

    engine = "ICEBERG"

    def __init__(self, name, namespace=None, config_path=None):
        super().__init__(name)
        cfg = {}
        path = config_path or os.environ.get("GRAAL_ICEBERG_CONFIG", "/workspace/secrets/iceberg.json")
        uri = os.environ.get("GRAAL_ICEBERG_URI")
        token = os.environ.get("GRAAL_ICEBERG_TOKEN")
        if os.path.exists(path):
            with open(path) as f:
                cfg = json.load(f)
        # `properties` d'abord : en mode rest, l'`uri` de premier niveau est la façade, en LECTURE seule
        # (503 en écriture). GRAAL_ICEBERG_URI / _TOKEN restent la surcharge explicite (bancs d'essai).
        props = {k: v for k, v in (cfg.get("properties") or {}).items() if k != "type"}
        if uri or token or not props:
            uri = uri or cfg.get("uri")
            token = token or cfg.get("token")
            props = {"uri": uri, "token": token} if uri and token else {}
        self.namespace = namespace or os.environ.get("GRAAL_ICEBERG_NAMESPACE") or cfg.get("namespace")
        if not props.get("uri"):
            raise SasError(f"LIBNAME {self.name} ICEBERG : aucun catalogue pour ce run (pas de "
                           "/workspace/secrets/iceberg.json : façade coupée, ou identité du job sans droit "
                           "sur le catalogue).")
        from pyiceberg.catalog.rest import RestCatalog
        self.catalog = RestCatalog("graal", **props)
        if not self.namespace:
            raise SasError(f"LIBNAME {self.name} ICEBERG : namespace inconnu")

    def _id(self, member):
        return (self.namespace, member.lower())

    def get(self, member):
        from pyiceberg.exceptions import NoSuchTableError
        try:
            tbl = self.catalog.load_table(self._id(member))
        except NoSuchTableError:
            raise SasError(f"La table {self.name}.{member.upper()} n'existe pas (Iceberg {self.namespace}).")
        at = tbl.scan().to_arrow()
        props = tbl.properties or {}
        meta = props.get("graal.sas")
        if meta:
            at = at.replace_schema_metadata({META_KEY: meta.encode()})
        return from_arrow(at)

    def put(self, member, table):
        from pyiceberg.exceptions import NoSuchTableError
        at = to_arrow(table)
        plain = at.replace_schema_metadata(None)
        ident = self._id(member)
        meta = _meta_json(table)
        try:
            tbl = self.catalog.load_table(ident)
            # Un type changé (une date écrite en double avant le 2026-10-23) recrée la table, comme un nom.
            if [(f.name, str(f.field_type)) for f in tbl.schema().fields] != _iceberg_columns(plain.schema):
                self.catalog.drop_table(ident)
                raise NoSuchTableError(str(ident))
            tbl.overwrite(plain)
            with tbl.transaction() as tx:
                tx.set_properties({"graal.sas": meta})
        except NoSuchTableError:
            # Le namespace du locataire peut ne pas exister encore (catalogue neuf) : la façade ne laisse
            # créer que t_<locataire>, le seul que ce run nomme.
            from pyiceberg.exceptions import NamespaceAlreadyExistsError
            try:
                self.catalog.create_namespace(self.namespace)
            except NamespaceAlreadyExistsError:
                pass
            tbl = self.catalog.create_table(ident, schema=plain.schema, properties={"graal.sas": meta})
            tbl.append(plain)

    def exists(self, member):
        return self.catalog.table_exists(self._id(member))

    def delete(self, member):
        if self.exists(member):
            self.catalog.drop_table(self._id(member))

    def members(self):
        return sorted(t[-1].upper() for t in self.catalog.list_tables(self.namespace))


class PostgresLibrary(Library):
    engine = "POSTGRES"

    def __init__(self, name, opts, session):
        super().__init__(name)
        url = opts.get("URL")
        if url:
            m = re.match(r"^jdbc:postgresql://([^/:?]+)(?::(\d+))?/([^?]+)", url.strip())
            if not m:
                raise Unsupported(f"LIBNAME {name} JDBC", detail="seule une URL jdbc:postgresql:// est prise en charge")
            host, port, db = m.group(1), int(m.group(2) or 5432), m.group(3)
        else:
            host = opts.get("SERVER") or opts.get("HOST")
            port = int(opts.get("PORT") or 5432)
            db = opts.get("DATABASE") or opts.get("DB")
        if not host or not db:
            raise SasError(f"LIBNAME {name} : SERVER= et DATABASE= (ou URL=) sont obligatoires")
        user = opts.get("USER") or opts.get("UID")
        if not user:
            raise SasError(f"LIBNAME {name} : USER= est obligatoire")
        if user.startswith("${secret:"):
            user = resolve_secret(user, f"LIBNAME {name} USER=", session)
        pwd = opts.get("PASSWORD") or opts.get("PWD")
        password = resolve_secret(pwd, f"LIBNAME {name} PASSWORD=", session) if pwd else None
        self.schema = opts.get("SCHEMA") or "public"
        import sqlalchemy as sa
        self.engine_ = sa.create_engine(sa.engine.URL.create(
            "postgresql+psycopg2", username=user, password=password, host=host, port=port, database=db),
            pool_pre_ping=False)
        try:
            with self.engine_.connect() as c:
                c.exec_driver_sql("select 1")
        except Exception as e:  # noqa: BLE001 — le pilote lève des types variés
            raise SasError(f"LIBNAME {name} : connexion à PostgreSQL {host}:{port}/{db} impossible "
                           f"({type(e).__name__})")

    def get(self, member):
        import sqlalchemy as sa
        insp = sa.inspect(self.engine_)
        names = {n.lower(): n for n in insp.get_table_names(schema=self.schema)}
        real = names.get(member.lower())
        if real is None:
            raise SasError(f"La table {self.name}.{member.upper()} n'existe pas (schéma {self.schema}).")
        with self.engine_.connect() as c:
            df = pd.read_sql_table(real, c, schema=self.schema)
        return Table.from_dataframe(df)

    def put(self, member, table):
        df = table.df.copy()
        for c in table.columns:
            if c.is_char:
                df[c.name] = df[c.name].map(lambda v: None if v == "" else v)
        with self.engine_.begin() as c:
            df.to_sql(member.lower(), c, schema=self.schema, if_exists="replace", index=False)

    def exists(self, member):
        import sqlalchemy as sa
        return member.lower() in {n.lower() for n in sa.inspect(self.engine_).get_table_names(schema=self.schema)}

    def delete(self, member):
        import sqlalchemy as sa
        with self.engine_.begin() as c:
            c.execute(sa.text(f'drop table if exists "{self.schema}"."{member.lower()}"'))

    def members(self):
        import sqlalchemy as sa
        return sorted(n.upper() for n in sa.inspect(self.engine_).get_table_names(schema=self.schema))


def s3_filesystem(opts, session):
    import s3fs
    kw = {}
    key = opts.get("ACCESSKEY") or opts.get("KEYID")
    secret = opts.get("SECRETKEY") or opts.get("SECRET")
    if key or secret:
        if not (key and secret):
            raise SasError("LIBNAME S3 : ACCESSKEY= et SECRETKEY= vont ensemble")
        if key.startswith("${secret:"):
            key = resolve_secret(key, "LIBNAME S3 ACCESSKEY=", session)
        secret = resolve_secret(secret, "LIBNAME S3 SECRETKEY=", session)
        kw["key"], kw["secret"] = key, secret
    client = {}
    endpoint = opts.get("ENDPOINT") or os.environ.get("AWS_ENDPOINT_URL")
    if endpoint:
        client["endpoint_url"] = endpoint
    region = opts.get("REGION") or os.environ.get("AWS_DEFAULT_REGION")
    if region:
        client["region_name"] = region
    if client:
        kw["client_kwargs"] = client
    return s3fs.S3FileSystem(**kw)
