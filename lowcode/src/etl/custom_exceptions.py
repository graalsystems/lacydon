# SPDX-License-Identifier: Apache-2.0
import logging

from fastapi import Request
from fastapi.responses import JSONResponse

logger = logging.getLogger(__name__)


class InternalError(Exception):
    """Object InternalError."""

    def __init__(self, status_code, message: str, task_id: str):
        self.status_code = status_code
        self.message = message
        self.task_id = task_id
        super().__init__(self.message)


class UnsupportedTaskError(InternalError):
    """Un langage ne sait pas porter une tâche : le DAG est refusé à la vérification.

    Levée par `FrameworkVisitor` quand le langage demandé est celui qui ne sait pas faire ;
    sans langage demandé, ce langage est seulement retiré de la liste des frameworks
    compatibles. Jamais de code approximatif à la place.
    """

    def __init__(self, task_type: str, language: str, reason: str, task_id: str):
        self.task_type = task_type
        self.language = language
        self.reason = reason
        super().__init__(
            status_code=422,
            message=f"UnsupportedTaskError: task '{task_type}' ({task_id}) is not "
            f"supported by {language}: {reason}",
            task_id=task_id,
        )


def internal_error_exception_handler(request: Request, exc: InternalError):
    """Raise user-defined errors to handle bad formatted DAGs.

    Parameters
    ----------
    request : Request
        Request to execute.
    exc : InternalError
        Exception to raise.

    Returns
    -------
    JSONResponse
        Return the error information: status code, message and task id.

    """
    return JSONResponse(
        status_code=exc.status_code,
        content={"message": exc.message, "task_id": exc.task_id},
    )


class ServiceException(Exception):
    """Object ServiceException."""

    code: int

    def __init__(self, *, msg: str = ""):
        self.msg = msg


class NotFoundError(ServiceException):
    """Object NotFoundError."""

    code = 404

    def __init__(self, *, msg: str = "Item Not Found"):
        super().__init__(msg=msg)


class AuthorizationError(ServiceException):
    """Object AuthorizationError."""

    code = 403

    def __init__(self, *, msg: str = "Permission Denied"):
        super().__init__(msg=msg)


async def service_exception_handler(request: Request, exc: ServiceException):
    """Object service_exception_handler."""
    return JSONResponse(
        status_code=exc.code,
        content={"msg": exc.msg},
    )


# Champs dont la valeur reçue ne doit JAMAIS revenir dans une réponse 422 : une clé S3
# littérale y est refusée (correctif du 2026-09-29), et la réponse par défaut de FastAPI
# recopie l'entrée fautive (`input`) — donc la clé, jusque dans les journaux de l'appelant.
# Lot L07 (2026-10-10) : `private_key` (SFTP) et `token` (API REST) s'y ajoutent.
REDACTED_FIELDS = frozenset(
    {
        "access_key",
        "secret_key",
        "session_token",
        "endpoint",
        "password",
        "sas_token",
        "private_key",
        "token",
    }
)


async def request_validation_exception_handler(request, exc):
    """Le 422 de FastAPI, sans l'entrée fautive quand elle vise un identifiant."""
    from fastapi.encoders import jsonable_encoder
    from fastapi.responses import JSONResponse

    errors = []
    for error in exc.errors():
        error = dict(error)
        if REDACTED_FIELDS.intersection(str(part) for part in error.get("loc", ())):
            error.pop("input", None)
            error.pop("ctx", None)
        errors.append(error)
    return JSONResponse(status_code=422, content=jsonable_encoder({"detail": errors}))
