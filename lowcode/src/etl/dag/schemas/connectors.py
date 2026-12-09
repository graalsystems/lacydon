# SPDX-License-Identifier: Apache-2.0
import re
from typing import Annotated, Literal, Optional, Union

import adlfs
from pyarrow import fs
from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictBool,
    StrictInt,
    field_validator,
    model_validator,
)

from etl.dag.codegen import (
    HTTP_HEADER_PATTERN,
    S3_ACCESS_KEY_ENV,
    S3_ENDPOINT_ENV,
    S3_SECRET_KEY_ENV,
    S3_SESSION_TOKEN_ENV,
    UnsafeValueError,
    check_azure_container,
    check_azure_storage,
    check_connection_id,
    check_dotted_path,
    check_host,
    check_http_base_url,
    check_http_header,
    check_port_number,
    check_secret_ref,
    check_sql_db,
    check_sql_identifier,
    check_sql_url,
    check_ssh_fingerprint,
    connection_env_prefix,
    env_ref,
    http_base_url_parts,
    is_env_ref,
    py_env,
    py_literal,
    py_secret,
    py_str,
    sql_url_parts,
    var,
)
from etl.dag.schemas.enums import ConnectorType
from etl.dag.visitors.interfaces import IntVisited, IntVisitor


class Connector(BaseModel, IntVisited):
    def accept(self, visitor: IntVisitor):
        """Visit a read or write task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        visitor.visit(self)

    def storage_options_py(self) -> str:
        """Le `storage_options` du connecteur, en expression Python du code généré.

        Littéral pour les connecteurs sans secret (`local`) ; le connecteur S3 le
        surcharge pour lire ses identifiants dans l'environnement.
        """
        return py_literal(self.to_dict())


class FileConnector(Connector):
    """Defines how to connect to a file.

    Attributes
    ----------
    _prefix : str
        Prefix for file path.

    Methods
    -------
    accept(visitor)
        Visits a read or write task for a visitor.
    get_path(file_path, file_type, protocol)
        Returns the path to the file to access.

    """

    # pydantic 2 : un attribut dont le nom commence par « _ » est privé
    # d'office. Plus de `PrivateAttr()`, plus de
    # `Config.underscore_attrs_are_private` (supprimé en v2).
    _prefix: str = ""

    @property
    def prefix(self):
        """Get the file path prefix.

        Returns
        -------
        str
            File path prefix.
        """
        return self._prefix

    def get_path(self, file_path: str, file_type: str, protocol: str):
        """Get the path to a file by concatenating its path and type.

        Parameters
        ----------
        file_path : str
            Path to file.
        file_type : str
            Type of the file.
        protocol : str
            Protocol used to connect to distant buckets.
        """
        pass


class DBConnectorOptions(BaseModel):
    """Options to connect to a database."""

    pass


class DBConnector(Connector):
    """Connector for databases.

    Attributes
    ----------
    type : ConnectorType
        Database type of connector.
    options : DBConnectorOptions
        Options to connect to a database.
    """

    type: Literal[ConnectorType.DB] = Field(
        default=ConnectorType.DB,
        description="Connector type for a database connector like SQL",
        title="Database connector type",
    )
    options: Optional[DBConnectorOptions] = Field(
        default=None,
        description="Options to connect to a database.",
        title="Database connector options",
    )

    def to_dict(self):
        return self.options.to_dict()


class LocalConnectorOptions(BaseModel):
    """Options to connect to a local folder."""

    pass


class LocalConnector(FileConnector):
    """Connect to a local folder.

    Attributes
    ----------
    type : ConnectorType
        Local type of connector.
    _prefix : str
        Prefix to access the folder (default: empty string).
    """

    type: Literal[ConnectorType.LOCAL] = Field(
        default=ConnectorType.LOCAL,
        description="Connection to a local folder.",
        title="Local connector",
    )
    _prefix: str = ""

    def get_path(self, file_path: str, file_type: str, protocol: str):
        """Get the path to a file by concatenating its path and type.

        Here the protocol is not needed as we are connected to a file in a
        local folder.

        Parameters
        ----------
        file_path : str
            Path to file.
        file_type : str
            Type of the file.
        protocol : str
            Protocol used to connect to distant buckets.
        """
        return f"{self._prefix}{file_path}.{file_type}"

    def to_dict(self):
        return {}

    def get_filesystem(self):
        filesystem = fs.LocalFileSystem()
        return filesystem

    def lineage_namespace(self) -> str:
        return "file"


class S3ConnectorOptions(BaseModel):
    """Options to connect to a S3 bucket.

    Les identifiants ne sont PAS des clés : ce sont des références d'environnement aux
    noms fixes (`${AWS_ACCESS_KEY_ID}`, `${AWS_SECRET_ACCESS_KEY}`, et
    `${AWS_SESSION_TOKEN}` s'il y a un jeton). Le code généré lit ces variables par
    `os.environ` (`System.getenv` en Java) ; c'est graal-api qui les pose dans le pod,
    depuis le secret du bucket, par le Secret du run (ADR 0025). Une clé littérale est
    refusée (422) : elle finirait dans le code, l'archive, le pod et la base
    (correctif du 2026-09-29, `fix/lowcode-definition`).

    Attributes
    ----------
    bucket : str
        Bucket name.
    access_key : str
        Référence `${AWS_ACCESS_KEY_ID}` (défaut).
    secret_key : str
        Référence `${AWS_SECRET_ACCESS_KEY}` (défaut).
    session_token : str
        Référence `${AWS_SESSION_TOKEN}`, facultative.
    endpoint : str
        Absent, ou la seule référence `${AWS_ENDPOINT_URL}` : l'endpoint vient du
        BUCKET, pas du DAG. Un endpoint littéral est refusé (422) — revue de sécurité
        du 2026-09-30 : le DAG pouvait lire le bucket sur le vrai endpoint puis écrire
        (ou lire un pickle) sur un endpoint que contrôle l'auteur, avec les clés.
    """

    # Un champ inconnu est refusé : il n'y a rien à « ignorer » dans un connecteur qui
    # reçoit des identifiants.
    model_config = ConfigDict(extra="forbid")

    bucket: str = Field(
        description="The bucket to be connected to.", title="Bucket name"
    )
    access_key: str = Field(
        default=env_ref(S3_ACCESS_KEY_ENV),
        description=(
            "Environment reference to the S3 access key: only "
            f"'{env_ref(S3_ACCESS_KEY_ENV)}' is accepted, never a literal key."
        ),
        title="Access key",
    )
    secret_key: str = Field(
        default=env_ref(S3_SECRET_KEY_ENV),
        description=(
            "Environment reference to the S3 secret key: only "
            f"'{env_ref(S3_SECRET_KEY_ENV)}' is accepted, never a literal key."
        ),
        title="Secret key",
    )
    session_token: Optional[str] = Field(
        default=None,
        description=(
            "Environment reference to a S3 session token: only "
            f"'{env_ref(S3_SESSION_TOKEN_ENV)}' is accepted."
        ),
        title="Session token",
    )
    endpoint: Optional[str] = Field(
        default=None,
        description=(
            f"Absent, or '{env_ref(S3_ENDPOINT_ENV)}': the endpoint comes from the bucket."
        ),
        title="Endpoint",
    )
    region_name: Optional[str] = Field(
        default=None, description="The region of the endpoint.", title="Region Name"
    )

    # Le message ne cite JAMAIS la valeur reçue : c'est peut-être une vraie clé.
    @field_validator("access_key")
    @classmethod
    def _access_key_is_a_reference(cls, value):
        return _reference(value, S3_ACCESS_KEY_ENV, "access_key")

    @field_validator("secret_key")
    @classmethod
    def _secret_key_is_a_reference(cls, value):
        return _reference(value, S3_SECRET_KEY_ENV, "secret_key")

    @field_validator("session_token")
    @classmethod
    def _session_token_is_a_reference(cls, value):
        if value is None:
            return None
        return _reference(value, S3_SESSION_TOKEN_ENV, "session_token")

    @field_validator("endpoint")
    @classmethod
    def _endpoint_is_a_reference(cls, value):
        if value is None:
            return None
        return _reference(value, S3_ENDPOINT_ENV, "endpoint")

    @property
    def endpoint_is_reference(self) -> bool:
        return is_env_ref(self.endpoint, S3_ENDPOINT_ENV)

    def endpoint_py(self) -> str:
        """L'endpoint en expression Python : toujours lu dans l'environnement."""
        return py_env(S3_ENDPOINT_ENV)

    def storage_options_py(self) -> str:
        """Le `storage_options` fsspec/s3fs, en EXPRESSION Python (jamais un littéral de clé)."""
        entries = [
            f"'key': {py_env(S3_ACCESS_KEY_ENV)}",
            f"'secret': {py_env(S3_SECRET_KEY_ENV)}",
        ]
        if self.session_token:
            entries.append(f"'token': {py_env(S3_SESSION_TOKEN_ENV)}")
        client_kwargs = []
        if self.endpoint:
            client_kwargs.append(f"'endpoint_url': {self.endpoint_py()}")
        if self.region_name:
            client_kwargs.append(f"'region_name': {py_str(self.region_name)}")
        entries.append("'client_kwargs': {" + ", ".join(client_kwargs) + "}")
        return "{" + ", ".join(entries) + "}"

    def to_dict(self):
        """Les identifiants en clair, pour que le MOTEUR lise le bucket : impossible.

        Le moteur est sans secret (ADR 0009) : il n'a que des références. L'inférence de
        schéma (`POST /tasks/{id}/metadata`) sur S3 est donc refusée, en le disant.
        """
        raise UnsafeValueError(
            "connecteur s3 : le moteur low-code n'a pas les identifiants du bucket "
            "(références d'environnement seulement) ; il ne peut pas lire ce bucket"
        )


def _reference(value, name: str, field: str) -> str:
    if not is_env_ref(value, name):
        raise UnsafeValueError(
            f"connecteur s3 : « {field} » doit être la référence '{env_ref(name)}' ; "
            "une valeur littérale est refusée (clé : elle finirait dans le code généré ; "
            "endpoint : il vient du bucket)"
        )
    return value


class S3Connector(FileConnector):
    """Connect to a S3 bucket.

    Attributes
    ----------
    type : ConnectorType
        S3 connector type.
    options : S3ConnectorOptions
        Options to connect to a S3 bucket (i.e. credentials references).
    _prefix : str
        Prefix of the S3 bucket.
    """

    type: Literal[ConnectorType.S3] = Field(
        default=ConnectorType.S3,
        description="Connection to a S3 bucket.",
        title="S3 connector",
    )
    options: S3ConnectorOptions = Field(
        description="Options to connect to a S3 bucket (credentials references).",
        title="S3 connector options",
    )
    _prefix: str = "s3a://"

    def get_path(self, file_path: str, file_type, protocol: str):
        """Get the path to a file by concatenating its path and type.

        Connection to a S3 bucket where we read or write files.
        Here the protocol is not needed.

        Parameters
        ----------
        file_path : str
            Path to file.
        file_type : str
            Type of the file.
        protocol : str
            Protocol used to connect to distant buckets.
        """
        return f"{self._prefix}{self.options.bucket}/{file_path}.{file_type}"

    def get_model_path(self, file_path: str, file_type: str):
        """Get the path to a file by concatenating its path and type.

        Parameters
        ----------
        file_path : str
            Path to file.
        file_type : str
            Type of the file.
        """
        return f"{self._prefix}{self.options.bucket}/{file_path}.{file_type}"

    def to_dict(self):
        """Voir `S3ConnectorOptions.to_dict` : refusé, le moteur n'a pas de secret."""
        return self.options.to_dict()

    def storage_options_py(self) -> str:
        return self.options.storage_options_py()

    def get_connector_filesystem(self, task_id: str):
        """Get the code returning the S3FS Filesystem.

        Les identifiants sont lus dans l'environnement du conteneur ; l'endpoint et la
        région passent par `py_str` (C2 b, revue du 2026-09-27).

        Returns
        -------
        str
            S3FS Filesystem.
        """
        arguments = [
            f"key={py_env(S3_ACCESS_KEY_ENV)}",
            f"secret={py_env(S3_SECRET_KEY_ENV)}",
        ]
        if self.options.session_token:
            arguments.append(f"token={py_env(S3_SESSION_TOKEN_ENV)}")
        client_kwargs = []
        if self.options.endpoint:
            client_kwargs.append(f"'endpoint_url': {self.options.endpoint_py()}")
        if self.options.region_name:
            client_kwargs.append(f"'region_name': {py_str(self.options.region_name)}")
        if client_kwargs:
            arguments.append("client_kwargs={" + ", ".join(client_kwargs) + "}")
        return f"{var('fs', task_id)} = s3fs.S3FileSystem({', '.join(arguments)})"

    def get_filesystem(self):
        """Voir `to_dict` : le moteur ne lit pas un bucket S3."""
        return self.options.to_dict()

    def lineage_namespace(self) -> str:
        return f"s3://{self.options.bucket}"


class SQLConnectorOptions(BaseModel):
    """Options to connect to a SQL server."""

    pass


class SQLConnector(Connector):
    """Connect to a SQL server.

    Attributes
    ----------
    type : ConnectorType
        SQL connector type.
    options : SQLConnectorOptions
        Options to connect to a SQL server.
    """

    type: Literal[ConnectorType.SQL] = Field(
        default=ConnectorType.SQL,
        description="Connection to a SQL server.",
        title="SQL connector",
    )
    options: Optional[SQLConnectorOptions] = Field(
        default=None,
        description="Options to connect to the S3 bucket.",
        title="S3 connector options",
    )

    def to_dict(self):
        return self.options.to_dict()


class AzureConnectorOptions(BaseModel):
    """Options to connect to an Azure bucket.

    Attributes
    ----------
    storage_name : str
        Name of the Azure storage.
    sas_token : str
        SAS token to connect to Azure.
    container : str
        Name of the container.
    """

    storage_name: str = Field(
        description="Name of the Azure Blob Storage.", title="Storage name"
    )
    sas_token: str = Field(
        description=(
            "Reference '${secret:<id>}' to a platform secret holding the SAS token: "
            "never a literal (dette 34)."
        ),
        title="SAS token",
    )
    container: str = Field(
        description="Name of the Azure Blob Storage container.", title="Container name"
    )

    @field_validator("storage_name")
    @classmethod
    def _storage_name_is_an_account(cls, value):
        # Revue du 2026-10-02 (point 2) : "evil.example/x?" détournait l'hôte du jeton SAS.
        return check_azure_storage(value)

    @field_validator("container")
    @classmethod
    def _container_is_a_name(cls, value):
        return check_azure_container(value)

    @field_validator("sas_token")
    @classmethod
    def _sas_token_is_a_reference(cls, value):
        # Le message ne cite JAMAIS la valeur reçue.
        return check_secret_ref(value, "sas_token")

    def get_connection_string(self) -> str:
        """La chaîne de connexion avec le jeton EN CLAIR : le moteur ne l'a pas (ADR 0009)."""
        raise UnsafeValueError(
            "connecteur azure : le moteur low-code n'a pas le jeton SAS (référence de secret "
            "seulement) ; il ne peut pas lire ce conteneur"
        )

    def connection_string_py(self) -> str:
        """La chaîne de connexion en EXPRESSION Python : le jeton lu dans l'environnement."""
        prefix = f"BlobEndpoint=https://{self.storage_name}.blob.core.windows.net;SharedAccessSignature=?"
        return f"{py_str(prefix)} + {py_secret(self.sas_token)}"


class AzureConnector(FileConnector):
    """Connect to an Azure Blob Storage.

    Attributes
    ----------
    type : ConnectorType
        Azure Blob Storage connector type.
    options : SQLConnectorOptions
        Options to connect to an Azure Blob Storage.
    """

    type: Literal[ConnectorType.AZURE] = Field(
        default=ConnectorType.AZURE,
        description="Connect to an Azure Blob Storage.",
        title="Azure connector",
    )
    options: AzureConnectorOptions = Field(
        description="Options to connect to an Azure Blob Storage.",
        title="Azure connector options",
    )
    _prefix: str

    def get_path(self, file_path: str, file_type, protocol: str):
        """Get the path to a file by concatenating its path and type.

        Connection to an Azure bucket where we read or write files.
        Override the protocol for the Azure connection.

        Parameters
        ----------
        file_path : str
            Path to file.
        file_type : str
            Type of the file.
        protocol : str
            Protocol used to connect to distant buckets.
        """
        if protocol == "abfs":
            self._prefix = "abfs://"
            return (
                f"abfs://{self.options.container}@dfs.core.windows.net/"
                f"{file_path}.{file_type}"
            )

        elif protocol == "azfs":
            self._prefix = "azfs://"
            return (
                f"{self.prefix}{self.options.storage_name}/"
                f"{self.options.container}/{file_path}.{file_type}"
            )

        elif protocol == "wasbs":
            self._prefix = "wasbs://"
            return (
                f"{self.prefix}{self.options.container}@"
                f"{self.options.storage_name}"
                f".blob.core.windows.net/{file_path}.{file_type}"
            )

        else:
            raise Exception("Protocol unknown")  # Maybe switch to InternalException

    def to_dict(self):
        """Return all options of Azure Blob Storage.

        Returns
        -------
        dict
            Dictionary containing account name and connection string.
        """
        return {
            "account_name": self.options.storage_name,
            "connection_string": self.options.get_connection_string(),
        }

    def storage_options_py(self) -> str:
        """Le `storage_options` adlfs en EXPRESSION Python : le jeton lu dans l'environnement."""
        return (
            "{'account_name': "
            + py_str(self.options.storage_name)
            + ", 'connection_string': "
            + self.options.connection_string_py()
            + "}"
        )

    def get_filesystem(self):
        filesystem = adlfs.AzureBlobFileSystem(
            account_name=self.options.storage_name,
            connection_string=self.options.get_connection_string(),
        )
        return filesystem

    def lineage_namespace(self) -> str:
        return (
            f"abfss://{self.options.container}@{self.options.storage_name}"
            ".dfs.core.windows.net"
        )


# ── Lot L07 (2026-10-10) : SFTP, HDFS, API REST, Iceberg, CDC PostgreSQL ─────────────────────


def _remote_url(prefix: str, path: str) -> str:
    """`<prefix>/<chemin>` : un chemin relatif est pris depuis la racine du serveur."""
    return prefix + ("" if path.startswith("/") else "/") + path


def _user_name(value, what: str) -> str:
    if (
        not isinstance(value, str)
        or not 1 <= len(value) <= 128
        or any(ord(char) < 0x20 or ord(char) == 0x7F for char in value)
    ):
        raise UnsafeValueError(f"{what} refusé : 1 à 128 caractères, sans contrôle")
    return value


class SftpConnectorOptions(BaseModel):
    """Serveur SFTP. L'empreinte de la clé d'hôte est OBLIGATOIRE : le code généré la compare
    AVANT toute authentification (jamais `AutoAddPolicy`). Mot de passe OU clé privée, exactement
    un des deux, en référence `${secret:<id>}`."""

    model_config = ConfigDict(extra="forbid")

    host: str = Field(description="Host name or IPv4 address.", title="Host")
    port: StrictInt = Field(default=22, description="SSH port.", title="Port")
    username: str = Field(description="SSH user.", title="Username")
    password: Optional[str] = Field(
        default=None,
        description="Reference '${secret:<id>}' to the password (or private_key).",
        title="Password",
    )
    private_key: Optional[str] = Field(
        default=None,
        description="Reference '${secret:<id>}' to a PEM private key (or password).",
        title="Private key",
    )
    host_key: str = Field(
        description="OpenSSH fingerprint of the host key: 'SHA256:<43 base64 chars>'.",
        title="Host key fingerprint",
    )

    @field_validator("host")
    @classmethod
    def _host(cls, value):
        return check_host(value, "hôte SFTP")

    @field_validator("port")
    @classmethod
    def _port(cls, value):
        return check_port_number(value, "port SFTP")

    @field_validator("username")
    @classmethod
    def _username(cls, value):
        return _user_name(value, "utilisateur SFTP")

    @field_validator("password")
    @classmethod
    def _password(cls, value):
        return None if value is None else check_secret_ref(value, "password")

    @field_validator("private_key")
    @classmethod
    def _private_key(cls, value):
        return None if value is None else check_secret_ref(value, "private_key")

    @field_validator("host_key")
    @classmethod
    def _host_key(cls, value):
        return check_ssh_fingerprint(value)

    @model_validator(mode="after")
    def _one_credential(self):
        if (self.password is None) == (self.private_key is None):
            raise UnsafeValueError(
                "connecteur sftp : exactement un de « password » et « private_key » est "
                "attendu (refusé : aucun ou les deux)"
            )
        return self


class SftpConnector(FileConnector):
    type: Literal[ConnectorType.SFTP] = Field(
        default=ConnectorType.SFTP, description="SFTP server.", title="SFTP connector"
    )
    options: SftpConnectorOptions

    def get_path(self, file_path: str, file_type, protocol: str):
        # Même URL en Pandas et en PySpark : PySpark lit et écrit par Pandas sur le driver.
        return _remote_url(
            f"graalsftp://{self.options.host}:{self.options.port}",
            f"{file_path}.{file_type}",
        )

    def storage_options_py(self) -> str:
        """`gr.sftp_storage(...)` : enregistre le système de fichiers épinglé (protocole
        `graalsftp`) et rend ses options ; le secret est lu dans l'environnement."""
        options = self.options
        if options.password is not None:
            credential = f"password={py_secret(options.password)}"
        else:
            credential = f"private_key={py_secret(options.private_key)}"
        return (
            f"gr.sftp_storage(host={py_str(options.host)}, port={int(options.port)}, "
            f"username={py_str(options.username)}, host_key={py_str(options.host_key)}, "
            f"{credential})"
        )

    def to_dict(self):
        raise UnsafeValueError(
            "connecteur sftp : le moteur low-code n'a pas le secret (référence seulement) ; "
            "il ne peut pas lire ce serveur"
        )

    def lineage_namespace(self) -> str:
        return f"sftp://{self.options.host}:{self.options.port}"


# Principal Kerberos : nom[/instance]@REALM (même forme fermée que graal-api, DataConnections.PRINCIPAL).
_KERBEROS_PRINCIPAL = re.compile(
    r"^[A-Za-z0-9._-]{1,64}(/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$"
)


class HdfsConnectorOptions(BaseModel):
    """HDFS en authentification simple (`user`), ou Kerberos (ADR 0105, lot H1).

    Avec `kerberos`, le moteur ne voit JAMAIS la keytab : le run reçoit un ticket ouvert par
    l'init-container `kinit` de graal-api (`KRB5CCNAME`, `KRB5_CONFIG`), à condition que le job
    cite la connexion kerbérisée dans `options.connections`. Le code généré ne fait que
    demander l'authentification Kerberos à sa bibliothèque.
    """

    model_config = ConfigDict(extra="forbid")

    namenode: str = Field(description="Namenode host.", title="Namenode")
    http_port: StrictInt = Field(default=9870, description="WebHDFS port (Pandas).")
    rpc_port: StrictInt = Field(default=8020, description="RPC port (PySpark).")
    user: Optional[str] = Field(
        default=None, description="HDFS user (simple authentication).", title="User"
    )
    kerberos: StrictBool = Field(
        default=False,
        description="Kerberos authentication with the ticket of the run (the job cites the kerberized connection).",
        title="Kerberos",
    )
    service_principal: Optional[str] = Field(
        default=None,
        description="Kerberos principal of the namenode for RPC (PySpark), e.g. nn/_HOST@REALM.",
        title="Namenode principal",
    )

    @model_validator(mode="after")
    def _kerberos(self):
        if self.kerberos and self.user is not None:
            raise ValueError(
                "connecteur hdfs : `user` est sans objet avec `kerberos` (le ticket du run fait foi)"
            )
        if self.service_principal is not None:
            if not self.kerberos:
                raise ValueError(
                    "connecteur hdfs : `service_principal` demande `kerberos`"
                )
            if not _KERBEROS_PRINCIPAL.fullmatch(self.service_principal):
                raise ValueError(
                    "connecteur hdfs : `service_principal` doit être nom[/instance]@REALM"
                )
        return self

    @field_validator("namenode")
    @classmethod
    def _namenode(cls, value):
        return check_host(value, "namenode HDFS")

    @field_validator("http_port", "rpc_port")
    @classmethod
    def _ports(cls, value, info):
        return check_port_number(value, f"{info.field_name} HDFS")

    @field_validator("user")
    @classmethod
    def _user(cls, value):
        if value is None:
            return None
        return check_sql_identifier(value, "utilisateur HDFS")


class HdfsConnector(FileConnector):
    type: Literal[ConnectorType.HDFS] = Field(
        default=ConnectorType.HDFS, description="HDFS cluster.", title="HDFS connector"
    )
    options: HdfsConnectorOptions

    def get_path(self, file_path: str, file_type, protocol: str):
        # PySpark (« wasbs ») : RPC natif ; Pandas : WebHDFS par fsspec.
        options = self.options
        if protocol == "wasbs":
            prefix = f"hdfs://{options.namenode}:{options.rpc_port}"
        else:
            prefix = f"webhdfs://{options.namenode}:{options.http_port}"
        return _remote_url(prefix, f"{file_path}.{file_type}")

    def to_dict(self):
        # fsspec WebHDFS : `kerberos=True` passe par requests-kerberos (cache du ticket du run).
        if self.options.kerberos:
            return {"kerberos": True}
        return {} if self.options.user is None else {"user": self.options.user}

    def storage_options_py(self) -> str:
        return py_literal(self.to_dict())

    def lineage_namespace(self) -> str:
        return f"hdfs://{self.options.namenode}:{self.options.rpc_port}"


# ── API REST ──────────────────────────────────────────────────────────────────


class HttpAuthNone(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["none"] = "none"

    def py(self) -> str:
        return "{'type': 'none'}"


class HttpAuthBearer(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["bearer"] = "bearer"
    token: str = Field(description="Reference '${secret:<id>}' to the token.")

    @field_validator("token")
    @classmethod
    def _token(cls, value):
        return check_secret_ref(value, "token")

    def py(self) -> str:
        return "{'type': 'bearer', 'token': " + py_secret(self.token) + "}"


class HttpAuthBasic(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["basic"] = "basic"
    username: str
    password: str = Field(description="Reference '${secret:<id>}' to the password.")

    @field_validator("username")
    @classmethod
    def _username(cls, value):
        return _user_name(value, "utilisateur HTTP")

    @field_validator("password")
    @classmethod
    def _password(cls, value):
        return check_secret_ref(value, "password")

    def py(self) -> str:
        return (
            "{'type': 'basic', 'username': "
            + py_str(self.username)
            + ", 'password': "
            + py_secret(self.password)
            + "}"
        )


class HttpAuthHeader(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["header"] = "header"
    header: str = Field(description=f"Header name, {HTTP_HEADER_PATTERN}.")
    token: str = Field(description="Reference '${secret:<id>}' to the header value.")

    @field_validator("header")
    @classmethod
    def _header(cls, value):
        return check_http_header(value)

    @field_validator("token")
    @classmethod
    def _token(cls, value):
        return check_secret_ref(value, "token")

    def py(self) -> str:
        return (
            "{'type': 'header', 'header': "
            + py_str(self.header)
            + ", 'token': "
            + py_secret(self.token)
            + "}"
        )


HttpAuth = Annotated[
    Union[HttpAuthNone, HttpAuthBearer, HttpAuthBasic, HttpAuthHeader],
    Field(discriminator="type"),
]


class HttpConnectorOptions(BaseModel):
    model_config = ConfigDict(extra="forbid")

    base_url: str = Field(
        description="'http(s)://<host>(:<port>)?' only: no path, query nor credentials."
    )
    auth: HttpAuth = Field(default_factory=HttpAuthNone)

    @field_validator("base_url")
    @classmethod
    def _base_url(cls, value):
        return check_http_base_url(value)


class HttpConnector(Connector):
    type: Literal[ConnectorType.HTTP] = Field(
        default=ConnectorType.HTTP, description="REST API.", title="HTTP connector"
    )
    options: HttpConnectorOptions

    def lineage_namespace(self) -> str:
        scheme, host, port = http_base_url_parts(self.options.base_url)
        return f"{scheme}://{host}:{port}"


# ── Iceberg (par la façade REST de graal-api) ──────────────────────────────────


class IcebergConnectorOptions(BaseModel):
    """La table seulement : l'URI du catalogue, le jeton et le namespace par défaut (`t_<locataire>`)
    viennent du fichier `/workspace/secrets/iceberg.json` posé par graal-api, jamais du DAG."""

    model_config = ConfigDict(extra="forbid")

    table: str = Field(description="Table name (identifier).")
    namespace: Optional[str] = Field(
        default=None, description="Namespace (default: the tenant's, from the run)."
    )

    @field_validator("table")
    @classmethod
    def _table(cls, value):
        return check_sql_identifier(value, "table Iceberg")

    @field_validator("namespace")
    @classmethod
    def _namespace(cls, value):
        return (
            None if value is None else check_sql_identifier(value, "namespace Iceberg")
        )


class IcebergConnector(Connector):
    type: Literal[ConnectorType.ICEBERG] = Field(
        default=ConnectorType.ICEBERG, description="Iceberg table.", title="Iceberg"
    )
    options: IcebergConnectorOptions


# ── CDC PostgreSQL (réplication logique, pgoutput) ─────────────────────────────


class PostgresCdcConnectorOptions(BaseModel):
    """Lecture BORNÉE du flux de réplication logique d'UNE table (micro-lot)."""

    model_config = ConfigDict(extra="forbid")

    url: str = Field(description="'postgresql://<host>' only.")
    port: Optional[StrictInt] = Field(default=None, description="Port (default 5432).")
    db: str
    user: str
    password: str = Field(description="Reference '${secret:<id>}' to the password.")
    slot: str = Field(description="Logical replication slot (identifier).")
    publication: str = Field(description="Publication (identifier).")
    table: str = Field(description="'schema.table' or 'table' (schema public).")
    create: StrictBool = Field(
        default=True, description="Create the publication and the slot if missing."
    )

    @field_validator("url")
    @classmethod
    def _url(cls, value):
        check_sql_url(value)
        if sql_url_parts(value)[0] != "postgresql":
            raise UnsafeValueError(
                "connecteur postgresql_cdc : url postgresql:// seulement"
            )
        return value

    @field_validator("port")
    @classmethod
    def _port(cls, value):
        return None if value is None else check_port_number(value, "port PostgreSQL")

    @field_validator("db")
    @classmethod
    def _db(cls, value):
        return check_sql_db(value)

    @field_validator("user")
    @classmethod
    def _user(cls, value):
        return _user_name(value, "utilisateur PostgreSQL")

    @field_validator("password")
    @classmethod
    def _password(cls, value):
        return check_secret_ref(value, "password")

    @field_validator("slot", "publication")
    @classmethod
    def _identifiers(cls, value, info):
        return check_sql_identifier(value, f"{info.field_name} CDC")

    @field_validator("table")
    @classmethod
    def _table(cls, value):
        parts = value.split(".") if isinstance(value, str) else [value]
        if len(parts) > 2:
            raise UnsafeValueError("table CDC refusée : « schema.table » ou « table »")
        for part in parts:
            check_sql_identifier(part, "table CDC")
        return value

    @property
    def host(self) -> str:
        return sql_url_parts(self.url)[1]

    @property
    def effective_port(self) -> int:
        return self.port or 5432

    @property
    def schema_name(self) -> str:
        return self.table.split(".")[0] if "." in self.table else "public"

    @property
    def table_name(self) -> str:
        return self.table.split(".")[-1]


class PostgresCdcConnector(Connector):
    type: Literal[ConnectorType.POSTGRESQL_CDC] = Field(
        default=ConnectorType.POSTGRESQL_CDC,
        description="PostgreSQL logical replication (pgoutput).",
        title="PostgreSQL CDC",
    )
    options: PostgresCdcConnectorOptions

    def lineage_namespace(self) -> str:
        return f"postgres://{self.options.host}:{self.options.effective_port}"


def check_records_path(value):
    return None if value is None else check_dotted_path(value, "records_path")


# ── Magasins gérés non SQL (ADR 0120, 2026-11-14) ──────────────────────────────


class DatastoreConnectorOptions(BaseModel):
    """L'id (UUID) d'une connexion du projet, rien d'autre : ni hôte, ni port, ni utilisateur, ni
    secret. graal-api lie la connexion au job (ADR 0109) et pose `LOWCODE_CONN_<ID>_*` dans le pod."""

    model_config = ConfigDict(extra="forbid")

    connection: str = Field(
        description="Id (UUID) of a connection of the project (Neo4j, Qdrant, Milvus or "
        "OpenSearch).",
        title="Connection",
    )

    @field_validator("connection")
    @classmethod
    def _connection(cls, value):
        return check_connection_id(value)


class DatastoreConnector(Connector):
    """Base des quatre connecteurs de magasin géré : l'id de connexion seulement."""

    options: DatastoreConnectorOptions

    @property
    def env_prefix(self) -> str:
        return connection_env_prefix(self.options.connection)

    def connection_py(self) -> str:
        """`gr.connection('<PRÉFIXE>', '<uuid>')` : le module d'exécution lit les variables."""
        return (
            f"gr.connection({py_str(self.env_prefix)}, "
            f"{py_str(self.options.connection)})"
        )


class Neo4jConnector(DatastoreConnector):
    type: Literal[ConnectorType.NEO4J] = Field(
        default=ConnectorType.NEO4J,
        description="Neo4j graph (Query API).",
        title="Neo4j",
    )


class QdrantConnector(DatastoreConnector):
    type: Literal[ConnectorType.QDRANT] = Field(
        default=ConnectorType.QDRANT, description="Qdrant vector store.", title="Qdrant"
    )


class MilvusConnector(DatastoreConnector):
    type: Literal[ConnectorType.MILVUS] = Field(
        default=ConnectorType.MILVUS,
        description="Milvus vector store (REST v2).",
        title="Milvus",
    )


class OpenSearchConnector(DatastoreConnector):
    type: Literal[ConnectorType.OPENSEARCH] = Field(
        default=ConnectorType.OPENSEARCH,
        description="OpenSearch search engine.",
        title="OpenSearch",
    )
