# SPDX-License-Identifier: Apache-2.0
import logging
from abc import ABC
from typing import List, Optional

import docker
from starlette.config import Config

from tests.config import E2E_PATHS, E2E_PATHS_LOCAL
from tests.e2e.components.component_spec import ComponentSpec
from tests.schema import E2EPaths

# dotenv.load_dotenv()
config = Config(".env")
# Les tests ne sont pas lancés depuis src
LOG_CONFIG = config("LOG_CONFIG", default="src/etl/logging.conf")
DOCKER_USERNAME = config("DOCKER_USERNAME")
DOCKER_PASSWORD = config("DOCKER_PASSWORD")
# logging.config.fileConfig(fname=LOG_CONFIG, disable_existing_loggers=False)
logger = logging.getLogger(__name__)


class ContainerSpec(ComponentSpec, ABC):
    def __init__(
        self,
        image: str,
        test_locally: Optional[bool] = False,
        commands: Optional[List[str]] = None,
        local_maven_repo: Optional[str] = None,
        **kwargs,
    ):
        self.client = docker.from_env(timeout=180)
        self.commands = commands if commands else []
        self.image = image
        self.local_maven_repo = local_maven_repo
        self.params = kwargs
        self.container = None
        self.paths: E2EPaths = E2E_PATHS if not test_locally else E2E_PATHS_LOCAL

    def set_container(self, container):
        self.container = container

    def create(self):
        self.pull()
        self.set_container(container=self.run())
        self.setup()

    def delete(self):
        self.container.stop()
        self.container.remove()

    def execute_command(self):
        for command in self.commands:
            _, stream = self.container.exec_run(command, stream=True)
            for data in stream:
                print(data.decode(), end="")

    def pull(self):
        self.client.images.pull(
            repository=self.image,
            auth_config={
                "password": DOCKER_PASSWORD,
                "username": DOCKER_USERNAME,
            },
        )

    def default_image_name(self):
        return self.image.replace("/", "_").replace(":", "_")

    def run(self):
        self.params.setdefault("volumes", self.get_volumes())
        self.params.setdefault("user", "0")
        self.params.setdefault("detach", True)
        self.params.setdefault("tty", True)
        self.params.setdefault("network", "graal_network")
        self.params.setdefault("entrypoint", "/bin/sh")
        self.params.setdefault("name", self.default_image_name())
        self.params["image"] = self.image

        return self.client.containers.run(**self.params)

    def setup(self):
        pass

    def get_volumes(self):
        pass
