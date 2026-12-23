# SPDX-License-Identifier: Apache-2.0
"""FastAPI entry point of the low-code engine.

The service is **internal** (never exposed publicly, proxied by graal-api) and
**stateless**: it receives a DAG and returns code. No database, no
migration, no secret; see `docs/adr/0009-lowcode-stateless-service.md`.
"""

import logging
import os

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from starlette_exporter import PrometheusMiddleware, handle_metrics
from starlette_exporter.optional_metrics import request_body_size, response_body_size

from etl.dag import router as dag

from .custom_exceptions import (
    InternalError,
    ServiceException,
    internal_error_exception_handler,
    request_validation_exception_handler,
    service_exception_handler,
)
from .log import TraceContextMiddleware, configure_logging
from .utils import LogEndpointFilter

tags_metadata = [
    {
        "name": "code",
        "description": "Operations dealing with **code generation**.",
    },
    {
        "name": "tasks",
        "description": "Perform operations on a DAG.",
    },
    {
        "name": "health",
        "description": "Health checks.",
    },
]

# Logs config: LOG_FORMAT=plain (default, logging.conf) or json (one JSON line, trace_id included).
configure_logging()

# Mount prefix. Empty by default: the service answers on `/`.
# Only used to absorb a prefix added by an upstream proxy (for instance
# `/api/v1`) WITHOUT touching the route code. See IMPORT.md, "calling
# conventions": until the backend has decided, this setting stays empty.
ROOT_PATH = os.getenv("LOWCODE_ROOT_PATH", "")


def generate_app() -> FastAPI:
    """Generate FastAPI app."""
    app = FastAPI(
        title="Low-code engine",
        description="""Low-code engine that generates code in multiple languages
        from a directed acyclic graph (DAG). Available languages are : Apache Beam
        (Python), Dask, Flink, Java Spark, Pandas and PySpark.
        """,
        version="0.0.1",
        openapi_tags=tags_metadata,
        root_path=ROOT_PATH,
    )
    return app


app = generate_app()

# Get metrics of API
app.add_middleware(
    PrometheusMiddleware,
    app_name="low-code",
    prefix="low_code",
    buckets=[0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0],
    # ignore health endpoints in metrics
    skip_paths=["/health/liveness", "/health/readiness"],
    optional_metrics=[request_body_size, response_body_size],
)

# The trace_id of the graal-api request (traceparent) on every log line, access included.
# Added AFTER Prometheus: Starlette places the last added middleware outermost.
app.add_middleware(TraceContextMiddleware)

# Filter out /metrics and /health
logging.getLogger("uvicorn.access").addFilter(LogEndpointFilter())

# Create route for metrics for prometheus to scrape
app.add_route("/metrics", handle_metrics)


@app.get(path="/")
async def home():
    """Home page of the API."""
    return {"msg": "ETL Web Service"}


@app.get(
    path="/health",
    summary="Health checks endpoints",
    description="Outputs the all the possible health endpoints.",
    tags=["health"],
    status_code=200,
)
async def health_endpoints():
    """Output the all the possible health endpoints."""
    return {"endpoints": ["liveness", "readiness"]}


@app.get(
    path="/health/liveness",
    summary="Health liveness check",
    description="Checks if the API is alive.",
    tags=["health"],
    status_code=200,
)
async def liveness_check():
    """Check if the API is alive.

    Returns
    -------
    str
        "Liveness check succeeded." if the API is alive.
    """
    return "Liveness check succeeded."


@app.get(
    path="/health/readiness",
    summary="Health readiness check",
    description="Checks if the API is ready.",
    tags=["health"],
    status_code=200,
)
async def readiness_check():
    """Check if the API is ready and everything mounted (if necessary).

    Returns
    -------
    str
        "Readiness check succeeded." if the API is ready.
    """
    return "Readiness check succeeded."


# Add the exceptions
app.add_exception_handler(InternalError, internal_error_exception_handler)
app.add_exception_handler(ServiceException, service_exception_handler)
app.add_exception_handler(RequestValidationError, request_validation_exception_handler)

# Include routes
app.include_router(dag.router)
