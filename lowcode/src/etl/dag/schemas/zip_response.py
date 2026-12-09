# SPDX-License-Identifier: Apache-2.0
from fastapi.responses import Response


class ZipResponse(Response):
    media_type = "application/zip"
