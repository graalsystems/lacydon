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
    """A language cannot carry a task: the DAG is refused at verification.

    Raised by `FrameworkVisitor` when the requested language is the one that cannot do it;
    without a requested language, that language is only removed from the list of compatible
    frameworks. Never approximate code instead.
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


# Fields whose received value must NEVER come back in a 422 response: a literal S3 key
# is refused there (fix of 2026-09-29), and FastAPI's default response
# copies the faulty input (`input`) — hence the key, right into the caller's logs.
# Lot L07 (2026-10-10): `private_key` (SFTP) and `token` (REST API) are added to them.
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
    """FastAPI's 422, without the faulty input when it concerns a credential."""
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
