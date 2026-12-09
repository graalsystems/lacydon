# SPDX-License-Identifier: Apache-2.0
import logging
from io import BytesIO

from fastapi.responses import StreamingResponse

from .enums import AcceptHeader


def get_streaming_response(mem_file: BytesIO):
    content_length = len(mem_file.getvalue())
    return StreamingResponse(
        iter([mem_file.getvalue()]),
        media_type=AcceptHeader.ZIP,
        headers={
            "Content-Disposition": "attachment; filename=etl_code_archive.zip",
            "Content-Length": str(content_length),
        },
    )


class LogEndpointFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        message = record.getMessage()
        if message.find("/metrics") != -1 or message.find("/health") != -1:
            return False
        else:
            return True
