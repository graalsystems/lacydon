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
        # Each piece STARTS with "\\ + line break" and never ends with
        # a backslash: the string stays valid whatever the last piece is
        # (the old form broke the syntax with a region and without a token).
        def config(key: str, value: str) -> str:
            return f" \\\n\t.config({py_str(key)}, {py_str(value)})"

        # Debt 12 (lifted on 2026-10-10): no more `spark.jars.packages` hadoop-aws 3.2.2:
        # Ivy has no network in the pod, and the image ships hadoop-aws 3.4.2 + the AWS
        # SDK v2 bundle in /opt/spark/jars.
        self.buffer.session.append(
            config("spark.hadoop.fs.s3a.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem")
        )

        # The credentials are READ from the container environment, never written
        # (fix of 2026-09-29): `os.environ[...]`, not a literal.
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
            # `spark.hadoop.`: without this prefix, Spark did not pass the option to Hadoop.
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
            # Debt 7 (lifted on 2026-10-10): temporary credentials (STS), token read from
            # the environment.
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
        # JDBC drivers of the spark-py image (/opt/spark/jars): pgjdbc 42.7.13, and since lot
        # L07 MariaDB Connector/J (mysql AND mariadb), mssql-jdbc, ojdbc11. Nothing is downloaded.
        pass

    # ── Lot L07 (2026-10-10) ──────────────────────────────────────────────────

    @dispatch(SftpConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        # `graalsftp` fsspec file system of the runtime module (pinned host key);
        # the secret is read through `os.environ`.
        self.buffer.modules.append("import os")
        self.buffer.modules.append(RUNTIME_IMPORT)
        self.buffer.requirements.append("fsspec")
        self.buffer.requirements.append("paramiko")

    @dispatch(HdfsConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        # Kerberos (ADR 0105, H1): Hadoop reads the run ticket (KRB5CCNAME) and krb5.conf
        # (java.security.krb5.conf, set by graal-api); the code carries neither keytab nor client principal.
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

    # Non-SQL managed data stores (ADR 0120): the connection id only; the runtime module reads
    # the `LOWCODE_CONN_<ID>_*` variables (`gr.connection`).
    @dispatch(DatastoreConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass
