# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    S3_ACCESS_KEY_ENV,
    S3_ENDPOINT_ENV,
    S3_SECRET_KEY_ENV,
    java_env,
    java_secret,
    java_str,
)
from etl.dag.schemas.connectors import (
    AzureConnector,
    LocalConnector,
    S3Connector,
    SQLConnector,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.java.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer(pom=StringBuffer())

    @staticmethod
    def conf_set(key: str, value: str) -> str:
        return f"\n\t\tconf.set({java_str(key)}, {java_str(value)});"

    @staticmethod
    def conf_set_code(key: str, expression: str) -> str:
        return f"\n\t\tconf.set({java_str(key)}, {expression});"

    @dispatch(S3Connector)
    def visit(self, connector):
        # Les identifiants sont LUS dans l'environnement du conteneur
        # (`System.getenv`), jamais écrits dans la source (correctif du 2026-09-29).
        self.buffer.session.append(
            self.conf_set_code(
                "spark.hadoop.fs.s3a.access.key", java_env(S3_ACCESS_KEY_ENV)
            )
            + self.conf_set_code(
                "spark.hadoop.fs.s3a.secret.key", java_env(S3_SECRET_KEY_ENV)
            )
        )

        if connector.options.endpoint is not None:
            # Toujours la référence : l'endpoint vient du bucket (S3ConnectorOptions).
            endpoint = java_env(S3_ENDPOINT_ENV)
            self.buffer.session.append(
                self.conf_set_code("spark.hadoop.fs.s3a.endpoint", endpoint)
            )
            self.buffer.session.append(
                self.conf_set("fs.s3a.path.style.access", "true")
            )

        if connector.options.region_name is not None:
            self.buffer.session.append(
                self.conf_set("fs.s3a.endpoint.region", connector.options.region_name)
            )

        if connector.options.session_token is not None:
            pass
            # Implementer ici la connexion avec token
        else:
            self.buffer.session.append(
                """conf.set("spark.hadoop.fs.s3a.aws.credentials.provider", "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider");"""
            )

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        host = f"{connector.options.storage_name}.blob.core.windows.net"
        self.buffer.session.append(
            self.conf_set(f"fs.azure.account.auth.type.{host}", "SAS")
        ).append(
            self.conf_set(
                f"fs.azure.sas.token.provider.type.{host}",
                "org.apache.hadoop.fs.azurebfs.sas.FixedSASTokenProvider",
            )
        ).append(
            self.conf_set_code(
                f"fs.azure.sas.{connector.options.container}.{host}",
                java_secret(connector.options.sas_token),
            )
        )

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.hadoop</groupId>
                            <artifactId>hadoop-azure</artifactId>
                            <version>${spark.version}</version>
                            <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(SQLConnector)
    def visit(self, connector):
        # AUCUN pilote JDBC dans l'image jvm (vérifié le 2026-10-02) : un connecteur SQL Java
        # Spark échouera à la connexion (« No suitable driver »). Dette ouverte.
        pass
