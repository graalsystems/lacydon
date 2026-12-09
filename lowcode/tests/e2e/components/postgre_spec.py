# SPDX-License-Identifier: Apache-2.0
from os.path import join

from tests.config import SQL_CONTAINER_NAME
from tests.e2e.components.container_spec import ContainerSpec


class PostgreSpec(ContainerSpec):
    def __init__(self):
        super().__init__(
            image="postgres",
            name=SQL_CONTAINER_NAME,
            ports={"5432/tcp": 5432},
            environment=[
                "POSTGRES_USER=graal",
                "POSTGRES_PASSWORD=changeme-docker-test",
                "POSTGRES_DB=graal_sql",
            ],
            entrypoint=None,
        )

    def get_volumes(self):
        return {
            join(self.paths.data, "init.sql"): {
                "bind": "/docker-entrypoint-initdb.d/init.sql",
                "mode": "rw",
            }
        }

    def setup(self):
        self.container.reload()
