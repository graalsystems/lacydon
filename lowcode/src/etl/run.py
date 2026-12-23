# SPDX-License-Identifier: Apache-2.0
"""Startup of the ASGI server (`python -m etl.run` or `graal-lowcode`)."""

import logging

import uvicorn

from etl.config import HOST, PORT, WORKERS
from etl.log import configure_logging, logging_config


def main() -> None:
    """Starts uvicorn with the configuration from the environment."""
    configure_logging()
    logger = logging.getLogger(__name__)
    logger.info("API start on %s:%s (%s worker(s))", HOST, PORT, WORKERS)

    uvicorn.run(
        "etl.main:app",
        host=HOST,
        port=PORT,
        log_config=logging_config(),
        workers=WORKERS,
    )

    logger.info("API shutdown")


if __name__ == "__main__":
    main()
