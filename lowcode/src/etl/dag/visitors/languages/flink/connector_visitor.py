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
        # flink-conf.yaml is not code but configuration: a line break
        # in a value would add a key to it (`env.java.opts`…). `conf_value`
        # refuses it (422), as well as "#" and control characters.
        #
        # The credentials are NO LONGER written (fix of 2026-09-29): `flink-conf.yaml`
        # cannot read an environment variable, and a key here ended up in
        # the archive. Without `s3.access-key`, Flink's S3 file systems use AWS's
        # default credentials chain, which reads AWS_ACCESS_KEY_ID and
        # AWS_SECRET_ACCESS_KEY from the environment. NOT VERIFIED on a real Flink run.
        options = connector.options
        self.buffer.config.append("s3.path.style.access: true")

        if options.endpoint is not None:
            # Still the `${AWS_ENDPOINT_URL}` reference (S3ConnectorOptions):
            # flink-conf.yaml does not read the environment, the AWS SDK reads
            # AWS_ENDPOINT_URL itself. NOT VERIFIED on a real Flink run.
            self.buffer.config.append(
                "# s3.endpoint: AWS_ENDPOINT_URL, read from the environment"
            )

        if options.region_name is not None:
            # The closing parenthesis of the old code ("…region: eu-west-1)") was
            # a typo: it went into the value.
            self.buffer.config.append(
                f"fs.s3a.endpoint.region: {conf_value(options.region_name)}"
            )

        # No more `hadoop-aws` (nor `hadoop-client`) in the generated pom (2026-10-15): the generated
        # Flink code only uses the Table API (no org.apache.hadoop import), S3 is read by
        # the flink-s3-fs-hadoop plugin of the `flink` image. These two `provided` dependencies
        # were never bundled, but forced on jvm-builder ~700 MB of repository and
        # CRITICAL CVEs (netty, bcprov, zookeeper from the AWS SDK and from Hadoop).

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass

    @dispatch(AzureConnector)
    def visit(self, connector):
        storage = conf_value(connector.options.storage_name, key=True)
        # The key stays validated (a `:` or a line break would be a conf injection).
        conf_value(connector.options.container, key=True)
        host = f"{storage}.blob.core.windows.net"
        self.buffer.config.append(f"fs.azure.account.auth.type.{host}: SAS").append(
            f"fs.azure.sas.token.provider.type.{host}: "
            "org.apache.hadoop.fs.azurebfs.sas.FixedSASTokenProvider"
        )
        # The Flink configuration is a static file, which does not read the environment:
        # the SAS token no longer goes into it in clear text (debt 34), and Flink + Azure is refused.
        raise UnsafeValueError(
            "azure connector: not available in Flink in this version (the SAS token "
            "would have to be written in clear text in the configuration)"
        )

    @dispatch(SQLConnector)
    def visit(self, connector):
        # NO JDBC driver in the flink image (checked on 2026-10-02): a Flink SQL connector
        # will fail to connect. Open debt.
        pass
