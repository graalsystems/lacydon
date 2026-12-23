# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.schemas.connectors import (
    AzureConnector,
    LocalConnector,
    S3Connector,
    SQLConnector,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.dask.buffer import Buffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    @dispatch(S3Connector)
    def visit(self, connector):
        # The credentials are read through `os.environ` (S3ConnectorOptions.storage_options_py).
        self.buffer.modules.append("import os")

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        self.buffer.requirements.append("fsspec")
        self.buffer.requirements.append("adlfs")

    @dispatch(SQLConnector)
    def visit(self, connector):
        pass
