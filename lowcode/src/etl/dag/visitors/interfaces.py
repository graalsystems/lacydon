# SPDX-License-Identifier: Apache-2.0
from abc import ABC, abstractmethod


class IntVisitor(ABC):
    @abstractmethod
    def visit(self, visited, add_visited=None):
        pass


class IntVisited(ABC):
    @abstractmethod
    def accept(self, visitor: IntVisitor):
        pass
