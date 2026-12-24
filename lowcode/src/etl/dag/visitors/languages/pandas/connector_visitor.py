# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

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
from etl.dag.visitors.languages.pandas.buffer import Buffer

logger = logging.getLogger(__name__)


class ConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    @dispatch(S3Connector)  # type: ignore[no-redef]
    def visit(self, connector):
        # The credentials are read through `os.environ` (S3ConnectorOptions.storage_options_py).
        self.buffer.modules.append("import os")
        self.buffer.requirements.append("s3fs")

    @dispatch(LocalConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)  # type: ignore[no-redef]
    def visit(self, connector):
        self.buffer.requirements.append("fsspec")
        self.buffer.requirements.append("adlfs")

    @dispatch(SQLConnector)  # type: ignore[no-redef]
    def visit(self, connector):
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
        # WebHDFS through fsspec (`fsspec.implementations.webhdfs`, which relies on requests).
        self.buffer.requirements.append("fsspec")
        self.buffer.requirements.append("requests")
        if connector.options.kerberos:
            # SPNEGO with the run ticket (KRB5CCNAME): fsspec WebHDFS delegates to requests-kerberos.
            self.buffer.requirements.append("requests-kerberos")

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
