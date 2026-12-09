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
            # prefix="dask",
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "requirements.txt"},
    )
    modules: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "src/code.py"},
    )
    session: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
            prefix="\ndef main(client=None):",
        ),
        metadata={"filename": "src/code.py"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            separator=Separator.CARRIAGE_SIMPLE_TAB,
            prefix="",
            suffix='\nif __name__ == "__main__":\n\tmain()',
        ),
        metadata={"filename": "src/code.py"},
    )
    pyproject: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            prefix=get_python_configuration(
                package="src",
                description="Run a pipeline in Dask",
                dependencies=['python = "^3.10"'],
            ),
            unique=True,
        ),
        metadata={"filename": "pyproject.toml"},
    )
