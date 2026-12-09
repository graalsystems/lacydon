# SPDX-License-Identifier: Apache-2.0
import logging

from etl.custom_exceptions import InternalError
from etl.dag.schemas.dag import Dag
from etl.dag.schemas.tasks import ReadTask
from etl.dag.visitors.enums import LanguageType

from .visitors.schema_hints import known_schemas
from .visitors.visitor_framework import FrameworkVisitor
from .visitors.visitor_schema import SchemaVisitor

logger = logging.getLogger(__name__)


def verify_schema(dag: Dag):
    """Check the validity of a given DAG.

    Parameters
    ----------
    dag : Dag
        DAG to test.

    Returns
    -------
    dict
        DAG task schema structure.
    """
    visitor = SchemaVisitor()
    dag.check(visitor)

    return visitor.tasks_schema


def verify_framework(dag: Dag, language: LanguageType = None):  # type: ignore[assignment]
    """Check the compatibility of the DAG.

    Parameters
    ----------
    dag : Dag
        DAG to test.
    language : LanguageType
        The used language.

    Returns
    -------
    list
        All frameworks compatible with the DAG.
    """
    visitor = FrameworkVisitor(language=language)
    dag.check(visitor)
    # 2026-10-27 : ce que seul le schéma révèle (noms de colonnes égaux à la casse près,
    # que DuckDB confond).
    visitor.check_schemas(dag, known_schemas(dag))

    return visitor.frameworks_list


def full_dag_check(dag: Dag, language: LanguageType = None):  # type: ignore[assignment]
    """Check the full DAG consistency.

    Parameters
    ----------
    dag : Dag
        DAG to test.
    language : LanguageType
        The used language.

    Returns
    -------
    schema :
        DAG task schema structure.
    framework :
        All frameworks compatible with the DAG.
    """
    schema = verify_schema(dag=dag)
    logger.info("Schema DAG verification complete.")
    framework = verify_framework(dag=dag, language=language)
    logger.info("Framework compatibility verification complete.")
    return schema, framework


def get_inferred_schema(read: ReadTask):
    """Infer Schema of the DataFrame."""
    schema = read.params.get_schema()

    structure = [
        {"name": name, "type": str(dtype)}
        for name, dtype in zip(schema.names, schema.types)
    ]

    return structure


def get_metadata(task_id: str, dag: Dag):
    task = dag.get_task(task_id)
    if task.type == "read":
        return get_inferred_schema(task)
    else:
        raise InternalError(
            status_code=422,
            message="Cannot infer schema from a non read task ",
            task_id=task_id,
        )
