# SPDX-License-Identifier: Apache-2.0
"""Émission sûre des valeurs d'un DAG dans le code généré.

Chantier C2 (b) de la revue du 2026-09-27 : les littéraux et les identifiants d'un DAG
étaient interpolés tels quels dans le code Pandas, PySpark, Dask, Beam, Java et Flink.
Une apostrophe (« Côte d'Azur ») cassait le code ; une valeur de filtre bien choisie
exécutait `os.system` sous l'identité du job.

Règle unique, appliquée par les six visiteurs : **aucune chaîne venue du DAG n'est
interpolée telle quelle dans du code**. Chaque chaîne passe par l'une de ces portes :

- littéral Python (valeur de filtre, chemin, clé, séparateur, nom de colonne passé à une
  API) : `py_str`, `py_value`, `py_literal` — `repr` d'un `str` exact ;
- littéral Java : `java_str`, `java_value` — échappement complet, y compris contre la
  traduction des `\\uXXXX` que javac applique AVANT l'analyse lexicale ;
- nom de variable dérivé d'un id de tâche (`df_<id>`, `table_<id>`…) : `var`, après
  validation par `TASK_ID_PATTERN` (le « - » des ids de la console devient « _ ») ;
- identifiant SQL (schéma, table) : `check_sql_identifier`, liste blanche stricte ;
- nom de colonne à l'intérieur d'un texte SQL ou DDL : `sql_quote` (backticks, backtick
  doublé), le texte entier passant ensuite par `py_str`/`java_str` ;
- valeur écrite dans `flink-conf.yaml` : `conf_value` (ni fin de ligne, ni caractère de
  contrôle, ni « # » : le lecteur de Flink couperait la ligne ou en créerait une autre).

Toute violation lève `UnsafeValueError`, sous-classe de `ValueError` : levée dans un
validateur pydantic elle devient un 422 de FastAPI ; levée à l'émission, le routeur la
traduit aussi en 422, avec le même message.
"""

import math
import re
from enum import Enum
from typing import Any, Iterable

# Ids de tâche : ce que produit la console (`readS3`, `readS3-2`, voir
# `web/apps/console/src/features/editor/graph-flow.ts`, `nextNodeId`) et ce que portent
# les DAG de référence (`task1`, `filter_house_character`). Rien d'autre : l'id finit
# dans un nom de variable.
TASK_ID_PATTERN = r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}"
# Schéma et table SQL : identifiant non quoté, 63 caractères au plus (limite PostgreSQL).
SQL_IDENTIFIER_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,62}"
PORT_PATTERN = r"[0-9]{1,5}"

_TASK_ID = re.compile(TASK_ID_PATTERN)
_SQL_IDENTIFIER = re.compile(SQL_IDENTIFIER_PATTERN)
_PORT = re.compile(PORT_PATTERN)
_ASCII_INT = re.compile(r"[0-9]+")
_CONF_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f#]")
_CONF_KEY_FORBIDDEN = re.compile(r"[\x00-\x20\x7f#:]")

_INT32_MAX = 2**31 - 1
_INT64_MAX = 2**63 - 1

_JAVA_ESCAPES = {
    "\\": "\\\\",
    '"': '\\"',
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
    "\b": "\\b",
    "\f": "\\f",
}


class UnsafeValueError(ValueError):
    """Une valeur du DAG ne peut pas être émise sans danger : le DAG est refusé (422)."""


def _text(value: Any) -> str:
    """Rend le contenu d'une chaîne sous forme de `str` exact.

    Un `Enum` à base `str` se formate en « SaveMode.OVERWRITE » et se représente en
    « <SaveMode.OVERWRITE: 'overwrite'> » : on prend sa valeur. Une sous-classe de `str`
    peut redéfinir `__repr__` : on repasse par `str.__str__`, qui rend un `str` exact.
    """
    if isinstance(value, Enum):
        value = value.value
    if not isinstance(value, str):
        raise UnsafeValueError(
            f"valeur de type {type(value).__name__} là où une chaîne est attendue"
        )
    return str.__str__(value)


# ── Python ────────────────────────────────────────────────────────────────────


def py_str(value: Any) -> str:
    """Littéral chaîne Python : `repr` d'un `str` exact, donc une seule ligne,
    guillemets, antislashs et fins de ligne échappés."""
    return str.__repr__(_text(value))


def py_value(value: Any) -> str:
    """Valeur de filtre : entier si la chaîne n'a que des chiffres ASCII, chaîne sinon.

    Reprend la sémantique historique (`v if v.isdecimal() else f"'{v}'"`) sans ses deux
    défauts : `isdecimal` accepte les chiffres non ASCII (« ١٢ », code invalide), et
    « 007 » était émis tel quel (SyntaxError en Python 3).
    """
    text = _text(value)
    if _ASCII_INT.fullmatch(text):
        return int.__repr__(int(text))
    return py_str(text)


def py_literal(value: Any) -> str:
    """Littéral Python d'une valeur JSON (None, booléen, nombre, chaîne, liste, dict).

    Construit le littéral récursivement plutôt que de faire confiance au `repr` d'un objet
    arbitraire : seul le `repr` d'un `str`, d'un `int` ou d'un `float` fini est garanti
    être un littéral Python.
    """
    if value is None or isinstance(value, bool):
        return repr(value)
    if isinstance(value, (str, Enum)):
        return py_str(value)
    if isinstance(value, int):
        return int.__repr__(value)
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(
                f"nombre non fini ({value!r}) : non émis dans le code"
            )
        return float.__repr__(value)
    if isinstance(value, (list, tuple)):
        return "[" + ", ".join(py_literal(item) for item in value) + "]"
    if isinstance(value, dict):
        return (
            "{"
            + ", ".join(f"{py_str(k)}: {py_literal(v)}" for k, v in value.items())
            + "}"
        )
    raise UnsafeValueError(
        f"valeur de type {type(value).__name__} : non émise dans le code"
    )


def py_list(values: Iterable[Any]) -> str:
    """Liste Python de littéraux."""
    return py_literal(list(values))


# ── Java ──────────────────────────────────────────────────────────────────────


def java_str(value: Any) -> str:
    """Littéral chaîne Java.

    javac traduit les `\\uXXXX` du source AVANT l'analyse lexicale : un `\\u0022` dans une
    chaîne fermerait la chaîne. D'où trois règles :
    - l'antislash est doublé, ce qui neutralise toute séquence `\\u` venue de l'utilisateur
      (un `\\u` précédé d'un nombre impair d'antislashs n'est pas un échappement Unicode) ;
    - guillemet et caractères de contrôle ont un échappement nommé ou octal, jamais `\\u` ;
    - tout caractère non ASCII est émis en `\\uXXXX` (paires de substitution au-delà du
      plan de base) : le source reste ASCII, indépendant de l'encodage du compilateur.
    """
    out = []
    for char in _text(value):
        code = ord(char)
        if char in _JAVA_ESCAPES:
            out.append(_JAVA_ESCAPES[char])
        elif code < 0x20 or code == 0x7F:
            out.append(f"\\{code:03o}")
        elif code < 0x80:
            out.append(char)
        else:
            units = char.encode("utf-16-be", "surrogatepass")
            for i in range(0, len(units), 2):
                out.append(f"\\u{int.from_bytes(units[i : i + 2], 'big'):04x}")
    return '"' + "".join(out) + '"'


def java_value(value: Any) -> str:
    """Valeur de filtre Java : `int` ou `long` si chiffres ASCII dans la plage, chaîne sinon."""
    text = _text(value)
    if _ASCII_INT.fullmatch(text):
        number = int(text)
        if number <= _INT32_MAX:
            return str(number)
        if number <= _INT64_MAX:
            return f"{number}L"
    return java_str(text)


def java_args(values: Iterable[Any]) -> str:
    """Arguments `String...` Java."""
    return ", ".join(java_str(value) for value in values)


# ── Identifiants ──────────────────────────────────────────────────────────────


def check_task_id(value: Any) -> str:
    """Valide un id de tâche (ou une dépendance) : il deviendra un nom de variable."""
    if not isinstance(value, str) or not _TASK_ID.fullmatch(value):
        raise UnsafeValueError(
            f"identifiant de tâche refusé : {value!r}. Attendu : 1 à 128 caractères "
            "parmi lettres ASCII, chiffres, « _ » et « - », le premier étant une "
            "lettre ou un chiffre"
        )
    return value


def var(prefix: str, task_id: Any) -> str:
    """Nom de variable du code généré pour une tâche : `var("df", "readS3-2")` → `df_readS3_2`."""
    return f"{prefix}_{check_task_id(task_id).replace('-', '_')}"


def check_sql_identifier(value: Any, what: str = "identifiant SQL") -> str:
    """Valide un schéma ou une table SQL : il entre dans une requête ou une option JDBC."""
    if not isinstance(value, str) or not _SQL_IDENTIFIER.fullmatch(value):
        raise UnsafeValueError(
            f"{what} refusé : {value!r}. Attendu : une lettre ASCII ou « _ », puis au plus "
            "62 lettres ASCII, chiffres ou « _ »"
        )
    return value


def check_port(value: Any) -> str:
    """Valide un port : 1 à 5 chiffres ASCII."""
    if not isinstance(value, str) or not _PORT.fullmatch(value):
        raise UnsafeValueError(f"port refusé : {value!r}. Attendu : 1 à 5 chiffres")
    return value


def sql_quote(name: Any) -> str:
    """Nom de colonne dans un texte SQL ou DDL (Spark, Flink/Calcite) : entre backticks,
    backtick doublé. Le texte SQL entier passe ensuite par `py_str` ou `java_str`."""
    return "`" + _text(name).replace("`", "``") + "`"


def conf_value(value: Any, *, key: bool = False) -> str:
    """Valeur (ou fragment de clé) écrite dans `flink-conf.yaml`.

    Le lecteur historique de Flink lit ce fichier ligne à ligne, coupe au premier « # »
    et sépare clé et valeur au premier « : ». Une fin de ligne permettrait donc d'ajouter
    une clé (`env.java.opts`, par exemple) : refusée, comme « # » et les caractères de
    contrôle. Dans une clé, l'espace et « : » sont aussi refusés.
    """
    text = _text(value)
    forbidden = _CONF_KEY_FORBIDDEN if key else _CONF_FORBIDDEN
    if forbidden.search(text):
        raise UnsafeValueError(
            "valeur refusée pour flink-conf.yaml : ni fin de ligne, ni caractère de "
            "contrôle, ni « # »" + (", ni espace, ni « : » dans une clé" if key else "")
        )
    return text


# ── Portes ajoutées avec les tâches de préparation (2026-09-28) ───────────────


def java_number(value: Any) -> str:
    """Littéral numérique Java : `int`, `long` (suffixe `L`) ou `double` fini.

    Un booléen n'est pas un nombre (en Python, `True` est un `int`) : refusé.
    """
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise UnsafeValueError(
            f"valeur de type {type(value).__name__} là où un nombre est attendu"
        )
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(
                f"nombre non fini ({value!r}) : non émis dans le code"
            )
        return float.__repr__(value)
    if -(2**31) <= value <= _INT32_MAX:
        return int.__repr__(value)
    if -(2**63) <= value <= _INT64_MAX:
        return f"{int.__repr__(value)}L"
    raise UnsafeValueError(f"entier hors de la plage d'un long Java : {value!r}")


def java_literal(value: Any) -> str:
    """Littéral Java d'une valeur JSON scalaire : booléen, nombre ou chaîne."""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return java_number(value)
    return java_str(value)


def sql_str(value: Any) -> str:
    """Littéral chaîne SQL (Flink/Calcite, Spark) : entre apostrophes, apostrophe doublée.

    Calcite ne connaît pas l'antislash comme échappement : seule l'apostrophe ferme la
    chaîne. Le texte SQL entier passe ensuite par `java_str` ou `py_str`.
    """
    return "'" + _text(value).replace("'", "''") + "'"


def sql_number(value: Any) -> str:
    """Littéral numérique SQL (DuckDB, Flink/Calcite, Spark) : entier ou décimal FINI."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise UnsafeValueError(
            f"valeur de type {type(value).__name__} là où un nombre est attendu"
        )
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(f"nombre non fini ({value!r}) : non émis")
        return float.__repr__(value)
    return int.__repr__(value)


def sql_ident(name: Any) -> str:
    """Identifiant SQL standard (DuckDB) : entre guillemets doubles, guillemet doublé.

    Le caractère NUL est refusé : il tronquerait la requête dans le moteur."""
    text = _text(name)
    if "\x00" in text:
        raise UnsafeValueError("identifiant SQL : caractère NUL refusé")
    return '"' + text.replace('"', '""') + '"'


def ansi_str(value: Any) -> str:
    """Littéral chaîne SQL standard (DuckDB) : `sql_str`, sans caractère NUL."""
    text = _text(value)
    if "\x00" in text:
        raise UnsafeValueError("littéral SQL : caractère NUL refusé")
    return sql_str(text)


def literal_regex(value: Any) -> str:
    """Expression régulière (Java) qui reconnaît `value` LITTÉRALEMENT.

    `split` de Spark prend une expression régulière : un séparateur « . » ou « | »
    couperait partout. Chaque caractère qui n'est ni lettre ni chiffre est précédé d'un
    antislash — pour `java.util.regex`, un antislash devant un caractère non alphabétique
    le rend toujours littéral. Pas de `\\Q…\\E` : un « \\E » dans la valeur le fermerait.
    """
    return "".join(char if char.isalnum() else "\\" + char for char in _text(value))


# ── Identifiants S3 : des RÉFÉRENCES d'environnement, jamais des littéraux ─────────────
# Correctif du 2026-09-29 (fix/lowcode-definition) : les clés S3 d'un connecteur étaient
# recopiées en littéral dans le code généré, donc dans l'archive, le pod et la base. Un
# connecteur S3 ne porte plus que ces références, aux noms FIXES ; le code généré les lit
# dans l'environnement du conteneur, que graal-api alimente par `secretKeyRef` vers le
# Secret du run (ADR 0025). Le moteur reste sans secret (ADR 0009).
S3_ACCESS_KEY_ENV = "AWS_ACCESS_KEY_ID"
S3_SECRET_KEY_ENV = "AWS_SECRET_ACCESS_KEY"
S3_SESSION_TOKEN_ENV = "AWS_SESSION_TOKEN"
S3_ENDPOINT_ENV = "AWS_ENDPOINT_URL"


def env_ref(name: str) -> str:
    """La forme écrite dans le DAG : `${NOM}` (celle qu'émet déjà la console)."""
    return "${" + name + "}"


def is_env_ref(value: Any, name: str) -> bool:
    """Vrai si `value` est exactement la référence `${name}`."""
    return isinstance(value, str) and value == env_ref(name)


def py_env(name: str) -> str:
    """Expression Python qui lit la variable (le module doit importer `os`)."""
    return f"os.environ[{py_str(name)}]"


def java_env(name: str) -> str:
    """Expression Java qui lit la variable."""
    return f"System.getenv({java_str(name)})"


# --- Secrets d'un connecteur SQL ou Azure (dette 34, 2026-10-02) ---------------------------
#
# Le `password` d'un connecteur SQL et le `sas_token` d'un connecteur Azure ne sont plus des
# littéraux : ce sont des RÉFÉRENCES `${secret:<id>}` à un secret de la plateforme
# (`POST /secrets`, coffre du locataire, ADR 0015). Le code généré lit la variable
# `LOWCODE_SECRET_<ID>` de son environnement ; c'est graal-api qui l'y pose, depuis ce secret,
# si l'IDENTITÉ du job a `/secret/read` dessus, par le Secret du run (ADR 0025). Le moteur, lui,
# ne voit jamais la valeur (ADR 0009). Un littéral est refusé (422), sans jamais être recopié.

SECRET_ID_PATTERN = r"[a-z0-9][a-z0-9-]{0,63}"
SECRET_ENV_PREFIX = "LOWCODE_SECRET_"
_SECRET_REF = re.compile(r"\$\{secret:(" + SECRET_ID_PATTERN + r")\}")


def is_secret_ref(value: Any) -> bool:
    """Vrai si `value` est exactement une référence `${secret:<id>}`."""
    return isinstance(value, str) and _SECRET_REF.fullmatch(value) is not None


def check_secret_ref(value: Any, field: str) -> str:
    """La référence elle-même, ou UnsafeValueError — dont le message ne cite JAMAIS la valeur."""
    if not is_secret_ref(value):
        raise UnsafeValueError(
            f"« {field} » doit être une référence '${{secret:<id>}}' à un secret de la "
            "plateforme ; une valeur littérale est refusée (elle finirait dans le code généré, "
            "l'archive du run et la base)"
        )
    return value


def secret_env(value: Any) -> str:
    """Le nom de la variable d'environnement d'une référence : `LOWCODE_SECRET_<ID>`.

    Même règle que graal-api (`LowCodeCredentials.secretEnv`) : l'id en majuscules, `-` → `_`.
    """
    match = _SECRET_REF.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        raise UnsafeValueError("référence de secret invalide")
    return SECRET_ENV_PREFIX + match.group(1).upper().replace("-", "_")


def py_secret(value: Any) -> str:
    """Expression Python qui lit le secret référencé (le module doit importer `os`)."""
    return py_env(secret_env(value))


def java_secret(value: Any) -> str:
    """Expression Java qui lit le secret référencé."""
    return java_env(secret_env(value))


# --- Destination d'une source SQL ou Azure (revue de sécurité du 2026-10-02, point 2) ---------
#
# Le secret d'un connecteur est LIÉ à son hôte (label `lowcode-host` du secret, immuable, comparé
# par graal-api) : le DAG ne doit pas pouvoir détourner l'adresse — `storage_name =
# "evil.example/x?"`, une URL avec chemin, requête ou identifiants. Mêmes règles que graal-api
# (`LowCodeCredentials`) ; les messages ne citent jamais la valeur.

SQL_URL_PATTERN = r"(postgresql|mysql|mariadb|sqlserver|oracle)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)"
SQL_DB_PATTERN = r"[A-Za-z0-9_][A-Za-z0-9_-]{0,62}"
AZURE_STORAGE_PATTERN = r"[a-z0-9]{3,24}"
AZURE_CONTAINER_PATTERN = r"[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62}"
_SQL_URL = re.compile(SQL_URL_PATTERN)
_SQL_DB = re.compile(SQL_DB_PATTERN)
_AZURE_STORAGE = re.compile(AZURE_STORAGE_PATTERN)
_AZURE_CONTAINER = re.compile(AZURE_CONTAINER_PATTERN)


def _checked(value: Any, pattern, what: str) -> str:
    if not isinstance(value, str) or not pattern.fullmatch(value):
        raise UnsafeValueError(f"{what} refusé : attendu {pattern.pattern}")
    return value


def check_sql_url(value: Any) -> str:
    """`<schéma>://<hôte>`, sans port, chemin, requête ni identifiants (le port a son champ)."""
    return _checked(value, _SQL_URL, "url SQL")


def sql_url_parts(value: str) -> tuple:
    """(schéma, hôte) d'une URL déjà validée."""
    match = _SQL_URL.fullmatch(check_sql_url(value))
    return match.group(1), match.group(2)


def check_sql_db(value: Any) -> str:
    return _checked(value, _SQL_DB, "base SQL")


def check_azure_storage(value: Any) -> str:
    return _checked(value, _AZURE_STORAGE, "compte de stockage Azure")


def check_azure_container(value: Any) -> str:
    return _checked(value, _AZURE_CONTAINER, "conteneur Azure")


# --- Connecteurs du lot L07 (2026-10-10) : SFTP, HDFS, API REST, Iceberg, CDC ---------------
#
# Mêmes règles que pour SQL : la destination a une forme FERMÉE (le secret est lié à son hôte
# par graal-api), et les messages ne citent jamais la valeur reçue quand elle peut être un secret.

HOST_PATTERN = r"[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?"
SSH_FINGERPRINT_PATTERN = r"SHA256:[A-Za-z0-9+/]{43}"
HTTP_BASE_URL_PATTERN = r"(https?)://(" + HOST_PATTERN + r")(?::([0-9]{1,5}))?"
HTTP_PATH_PATTERN = r"/[A-Za-z0-9._~%/+,;=@:!$*'()-]{0,1023}"
HTTP_HEADER_PATTERN = r"[A-Za-z0-9-]{1,64}"
DOTTED_PATH_PATTERN = r"[A-Za-z0-9_-]{1,128}(?:\.[A-Za-z0-9_-]{1,128}){0,15}"
_HOST = re.compile(HOST_PATTERN)
_SSH_FINGERPRINT = re.compile(SSH_FINGERPRINT_PATTERN)
_HTTP_BASE_URL = re.compile(HTTP_BASE_URL_PATTERN)
_HTTP_PATH = re.compile(HTTP_PATH_PATTERN)
_HTTP_HEADER = re.compile(HTTP_HEADER_PATTERN)
_DOTTED_PATH = re.compile(DOTTED_PATH_PATTERN)
_PATH_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f?#\\]")
# En-têtes qu'une authentification « header » ne peut pas porter : ils changent le transport.
FORBIDDEN_HEADERS = frozenset(
    {"host", "content-length", "transfer-encoding", "connection", "cookie", "te"}
)

# Ports par défaut des SGBD (§1) : un `port` absent les prend.
SQL_DEFAULT_PORTS = {
    "postgresql": 5432,
    "mysql": 3306,
    "mariadb": 3306,
    "sqlserver": 1433,
    "oracle": 1521,
}


def check_host(value: Any, what: str = "hôte") -> str:
    """Nom d'hôte ou adresse IPv4 : même liste blanche que l'hôte d'une URL SQL."""
    return _checked(value, _HOST, what)


def check_port_number(value: Any, what: str = "port") -> int:
    """Port entier 1..65535 (un booléen n'est pas un port)."""
    if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= 65535:
        raise UnsafeValueError(f"{what} refusé : attendu un entier de 1 à 65535")
    return value


def check_ssh_fingerprint(value: Any) -> str:
    """Empreinte d'une clé d'hôte SSH au format d'OpenSSH : `SHA256:<43 caractères base64>`."""
    return _checked(value, _SSH_FINGERPRINT, "empreinte de clé d'hôte SSH")


def check_http_base_url(value: Any) -> str:
    """`http(s)://<hôte>(:<port>)?` : ni chemin, ni requête, ni identifiants."""
    value = _checked(value, _HTTP_BASE_URL, "base_url HTTP")
    port = _HTTP_BASE_URL.fullmatch(value).group(3)
    if port is not None and not 1 <= int(port) <= 65535:
        raise UnsafeValueError("base_url HTTP refusée : port hors de 1..65535")
    return value


def http_base_url_parts(value: str) -> tuple:
    """(schéma, hôte, port) d'une base_url déjà validée ; port par défaut 443 / 80."""
    match = _HTTP_BASE_URL.fullmatch(check_http_base_url(value))
    scheme, host, port = match.group(1), match.group(2), match.group(3)
    return scheme, host, int(port) if port else (443 if scheme == "https" else 80)


def check_http_path(value: Any) -> str:
    """Chemin d'API : commence par « / », caractères sûrs, ni « .. » ni « // »."""
    value = _checked(value, _HTTP_PATH, "chemin HTTP")
    if ".." in value.split("/") or "//" in value or "://" in value:
        raise UnsafeValueError("chemin HTTP refusé : ni « .. », ni « // », ni schéma")
    return value


def check_http_header(value: Any) -> str:
    value = _checked(value, _HTTP_HEADER, "nom d'en-tête HTTP")
    if value.lower() in FORBIDDEN_HEADERS:
        raise UnsafeValueError("nom d'en-tête HTTP refusé : en-tête de transport")
    return value


def check_dotted_path(value: Any, what: str = "chemin pointé") -> str:
    """Chemin pointé `a.b.c` dans une réponse JSON (identifiants sûrs)."""
    return _checked(value, _DOTTED_PATH, what)


def check_remote_path(value: Any, what: str = "chemin") -> str:
    """Chemin d'un fichier distant (SFTP, HDFS) : ni « .. », ni schéma, ni « ? », « # »,
    antislash ou caractère de contrôle (ils changeraient l'URL fsspec ou WebHDFS)."""
    text = _text(value)
    if (
        not text
        or len(text) > 1024
        or _PATH_FORBIDDEN.search(text)
        or "://" in text
        or ".." in text.split("/")
    ):
        raise UnsafeValueError(
            f"{what} refusé : ni « .. », ni schéma, ni « ? », « # », antislash ou "
            "caractère de contrôle (1 à 1024 caractères)"
        )
    return text


# --- Magasins gérés non SQL (ADR 0120, 2026-11-14) : Neo4j, Qdrant, Milvus, OpenSearch -------
#
# Le DAG ne porte que l'id (UUID) d'une CONNEXION du projet : ni hôte, ni port, ni utilisateur, ni
# secret. graal-api lie chaque connexion citée au job (liaison implicite, ADR 0109) et pose dans le
# pod les variables `<PRÉFIXE>_BASE_URL`, `_HOST`, `_PORT`, `_USER`, `_PASSWORD`, `_SSLROOTCERT`, où
# `<PRÉFIXE>` = `connection_env_prefix(id)`. Les noms (labels, collections, index, champs) ont une
# forme FERMÉE : ils entrent dans une URL, un Cypher ou une expression Milvus construits par le
# module d'exécution, qui les revalide.

CONNECTION_ID_PATTERN = (
    r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
)
CONNECTION_ENV_PREFIX = "LOWCODE_CONN_"
# Même contrainte que graal-api sur un préfixe de liaison (ADR 0109).
CONNECTION_ENV_PATTERN = r"[A-Z][A-Z0-9_]{0,47}"
# Labels, types de relation et propriétés Neo4j ; champs Milvus ; colonnes d'id et de vecteur.
DATASTORE_NAME_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,127}"
# Champ de charge utile Qdrant ou de document OpenSearch : chemin pointé de noms simples.
DATASTORE_FIELD_PATH_PATTERN = (
    r"[A-Za-z_][A-Za-z0-9_]{0,127}(?:\.[A-Za-z_][A-Za-z0-9_]{0,127}){0,7}"
)
NEO4J_DATABASE_PATTERN = r"[a-z][a-z0-9.-]{2,62}"
QDRANT_COLLECTION_PATTERN = r"[A-Za-z0-9_][A-Za-z0-9_-]{0,254}"
MILVUS_COLLECTION_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,254}"
# Index OpenSearch : minuscules, ni « _ », « - » ni « + » en tête, ni joker ni virgule.
OPENSEARCH_INDEX_PATTERN = r"[a-z0-9][a-z0-9_-]{0,254}"
_CONNECTION_ID = re.compile(CONNECTION_ID_PATTERN)
_CONNECTION_ENV = re.compile(CONNECTION_ENV_PATTERN)
_DATASTORE_NAME = re.compile(DATASTORE_NAME_PATTERN)
_DATASTORE_FIELD_PATH = re.compile(DATASTORE_FIELD_PATH_PATTERN)
_NEO4J_DATABASE = re.compile(NEO4J_DATABASE_PATTERN)
_QDRANT_COLLECTION = re.compile(QDRANT_COLLECTION_PATTERN)
_MILVUS_COLLECTION = re.compile(MILVUS_COLLECTION_PATTERN)
_OPENSEARCH_INDEX = re.compile(OPENSEARCH_INDEX_PATTERN)


def check_connection_id(value: Any) -> str:
    """L'id d'une connexion du projet : un UUID canonique (8-4-4-4-12), rendu en minuscules."""
    return _checked(value, _CONNECTION_ID, "id de connexion (UUID)").lower()


def connection_env_prefix(connection_id: Any) -> str:
    """Préfixe des variables d'une connexion liée au job : `LOWCODE_CONN_<ID>`.

    `<ID>` = l'UUID en MAJUSCULES, SANS tirets (32 caractères hexadécimaux), soit 45 caractères.
    Contrat avec graal-api (`ConnectionBindings`, ADR 0109 et 0120) : la fonction Java qui pose les
    variables doit rendre la même chaîne pour le même UUID — test de parité :
    `00000000-0000-4000-8000-00000000abcd` → `LOWCODE_CONN_0000000000004000800000000000ABCD`.
    """
    prefix = (
        CONNECTION_ENV_PREFIX
        + check_connection_id(connection_id).replace("-", "").upper()
    )
    return _checked(prefix, _CONNECTION_ENV, "préfixe de connexion")


def check_datastore_name(value: Any, what: str = "nom") -> str:
    """Label, type de relation ou propriété Neo4j ; champ Milvus ; colonne d'id ou de vecteur."""
    return _checked(value, _DATASTORE_NAME, what)


def check_datastore_field(value: Any, what: str = "champ") -> str:
    """Champ Qdrant ou OpenSearch : nom simple ou chemin pointé de noms simples."""
    return _checked(value, _DATASTORE_FIELD_PATH, what)


def check_neo4j_database(value: Any) -> str:
    return _checked(value, _NEO4J_DATABASE, "base Neo4j")


def check_qdrant_collection(value: Any) -> str:
    return _checked(value, _QDRANT_COLLECTION, "collection Qdrant")


def check_milvus_collection(value: Any) -> str:
    return _checked(value, _MILVUS_COLLECTION, "collection Milvus")


def check_opensearch_index(value: Any) -> str:
    return _checked(value, _OPENSEARCH_INDEX, "index OpenSearch")
