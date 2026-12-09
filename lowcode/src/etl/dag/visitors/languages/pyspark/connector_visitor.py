# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    S3_ACCESS_KEY_ENV,
    S3_SECRET_KEY_ENV,
    S3_SESSION_TOKEN_ENV,
    py_env,
    py_secret,
    py_str,
)
from etl.dag.runtime import RUNTIME_IMPORT
from etl.dag.schemas.connectors import (
    AzureConnector,
    DatastoreConnector,
    HdfsConnector,
    HttpConnector,
    IcebergConnector,
    LocalConnector,
    PostgresCdcConnector,
    S3Connector,
    SftpConnector,
    SQLConnector,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.pyspark.buffer import Buffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    @dispatch(S3Connector)
    def visit(self, connector):
        # Chaque morceau COMMENCE par « \\ + fin de ligne » et ne finit jamais par
        # un antislash : la chaîne reste valide quel que soit le dernier morceau
        # (l'ancienne forme cassait la syntaxe avec une région et sans jeton).
        def config(key: str, value: str) -> str:
            return f" \\\n\t.config({py_str(key)}, {py_str(value)})"

        # Dette 12 (levée le 2026-10-10) : plus de `spark.jars.packages` hadoop-aws 3.2.2 —
        # Ivy n'a pas de réseau dans le pod, et l'image porte hadoop-aws 3.4.2 + le bundle AWS
        # SDK v2 dans /opt/spark/jars.
        self.buffer.session.append(
            config("spark.hadoop.fs.s3a.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem")
        )

        # Les identifiants sont LUS dans l'environnement du conteneur, jamais écrits
        # (correctif du 2026-09-29) : `os.environ[...]`, pas un littéral.
        def config_code(key: str, expression: str) -> str:
            return f" \\\n\t.config({py_str(key)}, {expression})"

        self.buffer.modules.append("import os")
        self.buffer.session.append(
            config_code("spark.hadoop.fs.s3a.access.key", py_env(S3_ACCESS_KEY_ENV))
        ).append(
            config_code("spark.hadoop.fs.s3a.secret.key", py_env(S3_SECRET_KEY_ENV))
        )

        if connector.options.endpoint is not None:
            self.buffer.session.append(
                config_code(
                    "spark.hadoop.fs.s3a.endpoint", connector.options.endpoint_py()
                )
            )
            # `spark.hadoop.` : sans ce préfixe, Spark ne passait pas l'option à Hadoop.
            self.buffer.session.append(
                config("spark.hadoop.fs.s3a.path.style.access", "true")
            )

        if connector.options.region_name is not None:
            self.buffer.session.append(
                config(
                    "spark.hadoop.fs.s3a.endpoint.region", connector.options.region_name
                )
            )

        if connector.options.session_token is not None:
            # Dette 7 (levée le 2026-10-10) : identifiants temporaires (STS), jeton lu dans
            # l'environnement.
            self.buffer.session.append(
                config(
                    "spark.hadoop.fs.s3a.aws.credentials.provider",
                    "org.apache.hadoop.fs.s3a.TemporaryAWSCredentialsProvider",
                )
            ).append(
                config_code(
                    "spark.hadoop.fs.s3a.session.token", py_env(S3_SESSION_TOKEN_ENV)
                )
            )
        else:
            self.buffer.session.append(
                config(
                    "spark.hadoop.fs.s3a.aws.credentials.provider",
                    "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider",
                )
            )

        self.buffer.requirements.append("s3fs")

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        storage = connector.options.storage_name
        container = connector.options.container
        host = f"{storage}.blob.core.windows.net"
        self.buffer.modules.append("import os")
        self.buffer.session.append(
            f".config({py_str('fs.azure.account.auth.type.' + host)}, 'SAS')"
        ).append(
            f".config({py_str('fs.azure.sas.token.provider.type.' + host)}, "
            f"'org.apache.hadoop.fs.azurebfs.sas.FixedSASTokenProvider')"
        ).append(
            f".config({py_str(f'fs.azure.sas.{container}.{host}')}, "
            f"{py_secret(connector.options.sas_token)})"
        )

    @dispatch(SQLConnector)
    def visit(self, connector):
        # Pilotes JDBC de l'image spark-py (/opt/spark/jars) : pgjdbc 42.7.13, et depuis le lot
        # L07 Connector/J MariaDB (mysql ET mariadb), mssql-jdbc, ojdbc11. Rien n'est téléchargé.
        pass

    # ── Lot L07 (2026-10-10) ──────────────────────────────────────────────────

    @dispatch(SftpConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        # Système de fichiers fsspec `graalsftp` du module d'exécution (clé d'hôte épinglée) ;
        # le secret est lu par `os.environ`.
        self.buffer.modules.append("import os")
        self.buffer.modules.append(RUNTIME_IMPORT)
        self.buffer.requirements.append("fsspec")
        self.buffer.requirements.append("paramiko")

    @dispatch(HdfsConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        # Kerberos (ADR 0105, H1) : Hadoop lit le ticket du run (KRB5CCNAME) et le krb5.conf
        # (java.security.krb5.conf, posé par graal-api) ; le code ne porte ni keytab ni principal client.
        if not connector.options.kerberos:
            return

        def config(key: str, value: str) -> str:
            return f" \\\n\t.config({py_str(key)}, {py_str(value)})"

        self.buffer.session.append(
            config("spark.hadoop.hadoop.security.authentication", "kerberos")
        )
        principal = connector.options.service_principal
        if principal is not None:
            self.buffer.session.append(
                config("spark.hadoop.dfs.namenode.kerberos.principal", principal)
            )

    @dispatch(HttpConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass

    @dispatch(IcebergConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass

    @dispatch(PostgresCdcConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass

    # Magasins gérés non SQL (ADR 0120) : l'id de connexion seulement ; le module d'exécution lit
    # les variables `LOWCODE_CONN_<ID>_*` (`gr.connection`).
    @dispatch(DatastoreConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass
