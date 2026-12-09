# SPDX-License-Identifier: Apache-2.0
from enum import Enum


class AcceptHeader(str, Enum):
    ZIP = "application/zip"
