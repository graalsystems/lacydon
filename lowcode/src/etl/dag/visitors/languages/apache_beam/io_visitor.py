# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_str, var
from etl.dag.schemas.params import CsvReader, CsvWriter, ParquetReader, ParquetWriter
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.languages.apache_beam.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


# Pas de `s3fs` dans le requirements.txt (2026-11-09) : Beam lit et écrit S3 par son propre système de
# fichiers (`apache-beam[aws]`, posé par le connecteur), jamais par fsspec. L'image beam-python ne le
# porte pas et graal-run n'a pas de sortie réseau : la ligne ne coûtait qu'un essai pip perdu par run.
class IOVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = Buffer()
        self.task = task

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, reader: ParquetWriter):
        self.buffer.logic.append(
            f"{var('df', self.task.dependency[0])}.to_{reader.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='azfs'))}, "
            f"storage_options={self.task.params.connector.storage_options_py()})"
        )

        self.buffer.modules.append("import apache_beam as beam").append(
            "from apache_beam.options.pipeline_options import PipelineOptions"
        ).append(f"from apache_beam.dataframe.io import to_{reader.type.value}")

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, reader: CsvWriter):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}.to_{reader.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='azfs'))}"
        )

        if reader.separator:
            buffer.append(f", sep={py_str(reader.separator)}")

        if not reader.header:
            buffer.append(", header=False")

        if not reader.index:
            buffer.append(", index=False")

        buffer.append(")")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import apache_beam as beam").append(
            "from apache_beam.options.pipeline_options import PipelineOptions"
        ).append(f"from apache_beam.dataframe.io import to_{reader.type.value}")

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.id)} = (\n"
            f"  p\n"
            # Le libellé porte l'id de la tâche : deux lectures du même fichier (ou
            # deux Parquet) donnaient deux transformations de même nom, refusées.
            f"  | {py_str(f'Read {self.task.id} {reader.path}.{reader.type.value}')}"
            f" >> read_{reader.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='azfs').replace('s3a', 's3'))}"
        )

        if reader.separator:
            buffer.append(f", sep={py_str(reader.separator)}")

        if reader.header:
            buffer.append(", header=0")

        if reader.delimiter:
            buffer.append(f", delimiter={py_str(reader.delimiter)}")

        buffer.append(")\n)")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import apache_beam as beam").append(
            "from apache_beam.options.pipeline_options import PipelineOptions"
        ).append(f"from apache_beam.dataframe.io import read_{reader.type.value}")

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.id)} = (\n"
            f"  p\n"
            f"  | {py_str(f'Read {self.task.id} {reader.type.value}')}"
            f" >> read_{reader.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='azfs'))})\n)"
        )

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import apache_beam as beam").append(
            "from apache_beam.options.pipeline_options import PipelineOptions"
        ).append(f"from apache_beam.dataframe.io import read_{reader.type.value}")
