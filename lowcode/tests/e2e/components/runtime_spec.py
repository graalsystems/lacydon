# SPDX-License-Identifier: Apache-2.0
from os.path import join

from tests.e2e.components.container_spec import ContainerSpec


class RuntimeSpec(ContainerSpec):
    def get_volumes(self):
        volumes = {
            join(self.paths.code, "conf"): {"bind": "/mnt/conf", "mode": "rw"},
            self.paths.code: {"bind": "/mnt/code", "mode": "rw"},
            self.paths.data: {"bind": "/mnt/data", "mode": "rw"},
            self.paths.results: {"bind": "/mnt/result", "mode": "rw"},
        }

        if self.local_maven_repo:
            volumes[join(self.local_maven_repo)] = {
                "bind": "/mnt/mvn_local",
                "mode": "rw",
            }

        return volumes
