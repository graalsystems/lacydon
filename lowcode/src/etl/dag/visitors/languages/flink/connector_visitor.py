# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import UnsafeValueError, conf_value
from etl.dag.schemas.connectors import (
    AzureConnector,
    LocalConnector,
    S3Connector,
    SQLConnector,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.flink.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer(pom=StringBuffer())

    @dispatch(S3Connector)
    def visit(self, connector):
        # flink-conf.yaml n'est pas du code mais une configuration : une fin de ligne
        # dans une valeur y ajouterait une clé (`env.java.opts`…). `conf_value` la
        # refuse (422), ainsi que « # » et les caractères de contrôle.
        #
        # Les identifiants ne sont PLUS écrits (correctif du 2026-09-29) : `flink-conf.yaml`
        # ne sait pas lire une variable d'environnement, et une clé ici finissait dans
        # l'archive. Sans `s3.access-key`, les systèmes de fichiers S3 de Flink prennent la
        # chaîne d'identifiants par défaut d'AWS, qui lit AWS_ACCESS_KEY_ID et
        # AWS_SECRET_ACCESS_KEY dans l'environnement. NON VÉRIFIÉ sur un run Flink réel.
        options = connector.options
        self.buffer.config.append("s3.path.style.access: true")

        if options.endpoint is not None:
            # Toujours la référence `${AWS_ENDPOINT_URL}` (S3ConnectorOptions) :
            # flink-conf.yaml ne lit pas l'environnement, le SDK AWS lit
            # AWS_ENDPOINT_URL lui-même. NON VÉRIFIÉ sur un run Flink réel.
            self.buffer.config.append(
                "# s3.endpoint : AWS_ENDPOINT_URL, lue dans l'environnement"
            )

        if options.region_name is not None:
            # La parenthèse finale de l'ancien code (« …region: eu-west-1) ») était
            # une coquille : elle entrait dans la valeur.
            self.buffer.config.append(
                f"fs.s3a.endpoint.region: {conf_value(options.region_name)}"
            )

        # Plus de `hadoop-aws` (ni `hadoop-client`) dans le pom généré (2026-10-15) : le code
        # Flink généré n'emploie que l'API Table (aucun import org.apache.hadoop), S3 est lu par
        # le greffon flink-s3-fs-hadoop de l'image `flink`. Ces deux dépendances `provided`
        # n'étaient jamais embarquées, mais imposaient à jvm-builder ~700 Mo de dépôt et des
        # CVE CRITICAL (netty, bcprov, zookeeper du SDK AWS et de Hadoop).

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        storage = conf_value(connector.options.storage_name, key=True)
        # La clé reste validée (un `:` ou un saut de ligne serait une injection de conf).
        conf_value(connector.options.container, key=True)
        host = f"{storage}.blob.core.windows.net"
        self.buffer.config.append(f"fs.azure.account.auth.type.{host}: SAS").append(
            f"fs.azure.sas.token.provider.type.{host}: "
            "org.apache.hadoop.fs.azurebfs.sas.FixedSASTokenProvider"
        )
        # La configuration Flink est un fichier statique, qui ne lit pas l'environnement :
        # le jeton SAS n'y entre plus en clair (dette 34), et Flink + Azure est refusé.
        raise UnsafeValueError(
            "connecteur azure : non disponible en Flink dans cette version (le jeton SAS "
            "devrait être écrit en clair dans la configuration)"
        )

    @dispatch(SQLConnector)
    def visit(self, connector):
        # AUCUN pilote JDBC dans l'image flink (vérifié le 2026-10-02) : un connecteur SQL Flink
        # échouera à la connexion. Dette ouverte.
        pass
