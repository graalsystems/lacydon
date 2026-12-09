# SPDX-License-Identifier: Apache-2.0
from dataclasses import dataclass, field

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
            separator=Separator.SIMPLE_CARRIAGE, unique=True
        ),
        metadata={"filename": "src/code.py"},
    )
    session: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            unique=True,
            prefix="p = beam.Pipeline(",
            suffix=")\n",
        ),
        metadata={"filename": "src/code.py"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            separator=Separator.SIMPLE_CARRIAGE,
            # `wait_until_finish` : le lanceur par défaut de Beam (Prism) est
            # asynchrone, un `p.run()` nu laissait le script finir avant le pipeline,
            # sans rien écrire et avec un code de sortie 0.
            suffix="\np.run().wait_until_finish()",
        ),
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
