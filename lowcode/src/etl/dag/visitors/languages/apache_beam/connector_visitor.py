# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    S3_ACCESS_KEY_ENV,
    S3_SECRET_KEY_ENV,
    py_env,
    py_secret,
    py_str,
)
from etl.dag.schemas.connectors import AzureConnector, LocalConnector, S3Connector
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.apache_beam.buffer import Buffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    @dispatch(S3Connector)
    def visit(self, connector):
        # Les identifiants sont LUS dans l'environnement (correctif du 2026-09-29).
        self.buffer.session.append("options=S3Options([").append(
            f"\n{py_str('--s3_access_key_id=')} + {py_env(S3_ACCESS_KEY_ENV)},"
        ).append(
            f"\n{py_str('--s3_secret_access_key=')} + {py_env(S3_SECRET_KEY_ENV)},"
        )

        if connector.options.endpoint is not None:
            self.buffer.session.append(
                f"\n{py_str('--s3_endpoint_url=')} + {connector.options.endpoint_py()},"
            )

        self.buffer.session.append("\n])")

        self.buffer.modules.append("import os").append(
            "from apache_beam.options.pipeline_options import S3Options"
        )
        self.buffer.requirements.append("apache-beam[aws]")

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        account_name = connector.options.storage_name
        # Revue du 2026-10-02 (14) : le jeton suivait le suffixe sans son nom de champ.
        connection_string = (
            f"DefaultEndpointsProtocol=https;AccountName={account_name};"
            "EndpointSuffix=core.windows.net;SharedAccessSignature="
        )

        # Dans `modules` (avant `p = beam.Pipeline(`) et non plus dans `session` :
        # l'ancien code écrivait `import os` À L'INTÉRIEUR de l'appel, ce qui
        # rendait tout export Beam + Azure syntaxiquement faux.
        self.buffer.modules.append("import os").append(
            f"os.environ['AZURE_STORAGE_CONNECTION_STRING'] = {py_str(connection_string)} + {py_secret(connector.options.sas_token)}"
        )
        self.buffer.requirements.append("apache-beam[azure]")
