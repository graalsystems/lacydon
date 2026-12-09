# SPDX-License-Identifier: Apache-2.0
import logging.config
from typing import List

from tests.e2e.components.component_spec import ComponentSpec

logger = logging.getLogger(__name__)


class ComponentsList:
    def __init__(self, *args):
        self.components: List[ComponentSpec] = list(args)

    def create(self):
        for component in self.components:
            component.create()

    def delete(self):
        for component in self.components:
            component.delete()

    def execute_code(self):
        for component in self.components:
            component.execute_command()

    def inject_data(self, dag):
        for component in self.components:
            dag = component.inject(dag=dag)
        return dag
