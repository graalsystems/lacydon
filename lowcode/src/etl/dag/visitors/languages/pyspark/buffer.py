# SPDX-License-Identifier: Apache-2.0
from dataclasses import dataclass, field

from etl.dag.runtime import RUNTIME_FILENAME, runtime_source
from etl.dag.visitors.enums import Separator
from etl.dag.visitors.utils import StringBuffer, VisitorBuffer


def get_python_configuration(package: str, description: str, dependencies: list[str]):
    dependency = "\n    ".join(dependencies)
    return rf"""
    [tool.poetry]
    name = "{package}"
    version = "0.1.0"
    description = "{description}"
    authors = ["graal.systems"]

    [tool.isort]
    line_length = 88
    multi_line_output = 3
    include_trailing_comma = true
    force_grid_wrap = 0
    use_parentheses = true
    ensure_newline_before_comments = true

    [tool.black]
    line_length = 88
    target_version = ['py38', 'py39']
    include = '\.pyi?$'

    [build-system]
    requires = ["poetry-core>=1.1.0"]
    build-backend = "poetry.core.masonry.api"

    [tool.poetry.dependencies]
    {dependency}
    """


@dataclass
class Buffer(VisitorBuffer):
    requirements: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "requirements.txt"},
    )
    modules: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix="from pyspark.sql import SparkSession",
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "src/code.py"},
    )
    session: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix="spark = SparkSession.builder"
            ".appName('Python Spark SQL basic Pipeline')"
            # Debt 12, lifted on 2026-10-10: NO `spark.jars.packages` at all any more (Ivy with no network
            # in the pod, and jackson 2.13 / hadoop-aws 3.2.2 conflicting with the image): the
            # jars come from the image (`/opt/spark/jars`), never from a download.
            # 2026-10-02 review (13): a secret (JDBC password, SAS token) read from
            # the environment goes into the Spark configuration: masked in the Environment
            # tab of the UI and in the event log.
            ".config('spark.redaction.regex',"
            " '(?i)secret|password|token|access[.]?key|sas')",
            suffix=".getOrCreate()",
            unique=True,
        ),
        metadata={"filename": "src/code.py"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(separator=Separator.SIMPLE_CARRIAGE),
        metadata={"filename": "src/code.py"},
    )
    pyproject: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            prefix=get_python_configuration(
                package="src",
                description="Run a pipeline in PySpark",
                dependencies=['python = "^3.11"'],
            ),
            unique=True,
        ),
        metadata={"filename": "pyproject.toml"},
    )
    # Lot L07 (2026-10-10): the runtime module, a STATIC file (no data from the DAG).
    runtime: StringBuffer = field(
        default_factory=lambda: StringBuffer(prefix=runtime_source(), unique=True),
        metadata={"filename": RUNTIME_FILENAME},
    )
