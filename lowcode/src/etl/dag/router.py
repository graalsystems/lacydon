# SPDX-License-Identifier: Apache-2.0
import logging
from typing import Any, Dict, List

from fastapi import APIRouter, HTTPException
from prometheus_client import Counter

from etl.dag.codegen import UnsafeValueError
from etl.dag.schemas.dag import Dag
from etl.dag.schemas.enums import ActionType
from etl.dag.schemas.requests import Action
from etl.dag.schemas.zip_response import ZipResponse
from etl.dag.service import full_dag_check, get_metadata
from etl.dag.visitors.enums import LanguageType
from etl.utils import get_streaming_response

logger = logging.getLogger(__name__)
router = APIRouter()
ok_status_code = 200
ko_status_code = 400
# Une valeur du DAG qui ne peut pas être émise sans danger (C2 b) : 422, comme
# les refus de validation pydantic, avec le même message.
unsafe_status_code = 422

# # set metric for /code route
# CODE_GENERATION_COUNT = Counter(
#     "low_code_request_code_generation_total",
#     "Count of code_generation() method",
#     labelnames=[
#         "app_name",
#         "method",
#         "method_name",
#         "path",
#         "status_code",
#         "language",
#     ],
# )

# # set metric for /tasks/actions route
# TASKS_ACTIONS_SUCCESS = Counter(
#     "low_code_request_tasks_actions_success",
#     "Count of tasks_actions() method",
#     labelnames=[
#         "app_name",
#         "method",
#         "method_name",
#         "path",
#         "status_code",
#         "language",
#     ],
# )
# TASKS_ACTIONS_TOTAL = Counter(
#     "low_code_request_tasks_actions_total",
#     "Count of tasks_actions() method",
#     labelnames=[
#         "app_name",
#         "method",
#         "method_name",
#         "path",
#         "status_code",
#         "language",
#     ],
# )


def increment_metric_counter(
    counter: Counter,
    path: str,
    app_name: str,
    method: str,
    status_code: int = 0,
    language: str = "None",
    method_name: str = "post_action",
):
    """Increment the metric counter.

    Parameters
    ----------
    counter : Counter to increment.
    status_code : int
        Status code of the request.
    language : str
        Language used.
    app_name : str
        Name of the application.
    method : str
        Method used.
    method_name : str
        Name of the method.
    path : str
        Path of the request.
    """
    counter.labels(
        app_name=app_name,
        method=method,
        method_name=method_name,
        path=path,
        status_code=status_code,
        language=language,
    ).inc()


# ----- DEPRECATED -----
@router.post(
    path="/code",
    response_class=ZipResponse,
    summary="Generate code",
    description="Generates the code for a given language and DAG.",
    tags=["code"],
)
async def code_generation(language: LanguageType, dag: Dag) -> Any:
    """Generate the code for a given language and DAG.

    Parameters
    ----------
    language : LanguageType
        Type of language for code output.
    dag : Dag
        Directed Acyclic Graph (DAG) to create.

    Returns
    -------
    ZipResponse
        Zip containing the requirement file and the code.

    Raises
    ------
    HTTPException
        Error during the process
    """
    try:
        logger.info("Keeping track of code_generation() calls that pass...")
        # increment_metric_counter(
        #     counter=CODE_GENERATION_COUNT,
        #     status_code=ok_status_code,
        #     language=language.value,
        #     app_name="low-code",
        #     method="POST",
        #     method_name="code_generation",
        #     path="/code",
        # )
        # Verify that the DAG is valid
        full_dag_check(dag=dag, language=language)
        logger.info("DAG schema is valid.")
        # If so, return the archive with code and requirements
        return get_streaming_response(dag.get_zipped_code(language=language))
    except UnsafeValueError as exception:
        raise HTTPException(
            status_code=unsafe_status_code, detail=str(exception)
        ) from exception
    except Exception as exception:
        logging.critical(exception, exc_info=True)
        logger.info("Keeping track of code_generation() calls that fail...")
        # increment_metric_counter(
        #     counter=CODE_GENERATION_COUNT,
        #     status_code=ko_status_code,
        #     language=language.value,
        #     app_name="low-code",
        #     method="POST",
        #     method_name="code_generation",
        #     path="/code",
        # )
        # Verify that the DAG is valid
        raise HTTPException(
            status_code=ko_status_code,
            detail="Error while processing the DAG.",
        ) from exception


@router.get(
    path="/tasks/actions",
    summary="Get available Dag actions",
    description="Returns the possible actions that can be done with a DAG object such "
    "as checking its validity or generate the associated code.",
    tags=["tasks"],
)
def get_tasks_actions():
    """Get available Dag actions.

    Returns
    -------
    list
        List of available actions.
    """
    return [action.value for action in ActionType]


@router.post(
    path="/tasks/actions",
    summary="Perform an action with a Dag",
    description="Allows to execute several actions such as check "
    "validity or generate the associated code.",
    tags=["tasks"],
)
async def tasks_actions(request: Action):
    """Perform an action with a Dag.

    Parameters
    ----------
    request : Contains the type of action to perform, the language and the Dag.

    Returns
    -------
    JSONResponse
        Response containing the result of the action.
    ZIPResponse
        Response containing the code corresponding to the Dag.
    """
    logger.info("Keeping track of overall POST tasks_actions calls...")
    # increment_metric_counter(
    #     counter=TASKS_ACTIONS_TOTAL,
    #     app_name="low-code",
    #     method="POST",
    #     path="/tasks/actions",
    # )

    try:
        request = request.root
        # Get the action to perform
        action_type = ActionType(request.type)
        # Get the DAG
        dag = request.dag
        # Get the language
        language = request.language
        # Perform the action
        if action_type == ActionType.VALIDITY_CHECK:
            logger.info("Checking DAG schema's validity...")
            response = full_dag_check(dag=dag, language=language)
            logger.info("Keeping track of POST validity_check calls that pass...")
            # increment_metric_counter(
            #     counter=TASKS_ACTIONS_SUCCESS,
            #     status_code=ok_status_code,
            #     language="None",
            #     app_name="low-code",
            #     method="POST",
            #     method_name="validity_check",
            #     path="/tasks/actions",
            # )
            return response
        elif action_type == ActionType.CODE:
            # Verify that the DAG is valid
            full_dag_check(dag=dag, language=language)
            logger.info("DAG schema is valid.")
            # If so, return the archive with code and requirements
            response = get_streaming_response(dag.get_zipped_code(language=language))
            logger.info("Keeping track of POST code_generation calls that pass...")
            # increment_metric_counter(
            #     counter=TASKS_ACTIONS_SUCCESS,
            #     status_code=ok_status_code,
            #     language=language.value,
            #     app_name="low-code",
            #     method="POST",
            #     method_name="code_generation",
            #     path="/tasks/actions",
            # )
            return response
        else:
            raise HTTPException(
                status_code=ko_status_code,
                detail="Action not found.",
            )
    except HTTPException:
        raise
    except UnsafeValueError as exception:
        raise HTTPException(
            status_code=unsafe_status_code, detail=str(exception)
        ) from exception
    except Exception as exception:
        logging.critical(exception, exc_info=True)
        # `detail` DOIT être sérialisable : passer l'exception elle-même
        # (legacy) faisait échouer l'encodage de la réponse et rendait un 500
        # opaque au lieu du 400 attendu.
        raise HTTPException(
            status_code=ko_status_code,
            detail=str(exception),
        ) from exception


@router.post(
    path="/tasks/{task_id}/metadata",
    status_code=200,
    response_model=List[Dict[str, str]],
    tags=["tasks"],
)
def get_task_metadata(task_id: str, dag: Dag):
    """
    Get the Task MetaData.

    Schema of the Dataset, Different files in the specified folder, bucket or storage...
    The inputs are the Dag and a specific task, to get the Task Metadata even
    if this depends on other tasks.
    """
    try:
        return get_metadata(task_id, dag)
    except Exception as exception:
        logger.error(exception)
        raise HTTPException(status_code=400, detail=str(exception)) from exception
