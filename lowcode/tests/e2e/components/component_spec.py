# SPDX-License-Identifier: Apache-2.0
from abc import ABC, abstractmethod


class ComponentSpec(ABC):
    @abstractmethod
    def create(self):
        pass

    @abstractmethod
    def delete(self):
        pass

    @abstractmethod
    def execute_command(self):
        pass

    def inject(self, dag):
        return dag
