# SPDX-License-Identifier: Apache-2.0
import logging
from abc import ABC

from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.utils import VisitorBuffer

logger = logging.getLogger(__name__)


class AbstractVisitor(IntVisitor, ABC):
    buffer: VisitorBuffer

    def to_zip(self):
        return self.buffer.to_zip()
