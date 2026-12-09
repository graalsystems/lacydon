# SPDX-License-Identifier: Apache-2.0
import logging
import os
import shutil
from os.path import join

import docker
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from starlette.config import Config
from starlette_exporter import PrometheusMiddleware, handle_metrics
from starlette_exporter.optional_metrics import request_body_size, response_body_size

from etl.custom_exceptions import InternalError, internal_error_exception_handler
from etl.dag import router as dag
from etl.utils import LogEndpointFilter
from tests.e2e.components.azure_blob_spec import AzureBlobSpec
from tests.e2e.components.components_list import ComponentsList
from tests.e2e.components.minio_spec import MinioSpec
from tests.e2e.components.postgre_spec import PostgreSpec
from tests.e2e.components.runtime_spec import RuntimeSpec
from tests.utils import read_dag

logger = logging.getLogger(__name__)


def pytest_addoption(parser):
    parser.addoption(
        "--maven_local_repo",
        action="store",
        default=None,
        help="Specify folder containing java dependencies",
        type=str,
    )
    parser.addoption(
        "--test_locally",
        action="store",
        default=False,
        help="True if you are executing the tests locally",
        type=bool,
    )


@pytest.fixture(scope="session")
def test_client() -> FastAPI:
    """Create a Timeline test app."""
    app = FastAPI(
        title="Low-code engine",
        description="""Low-code engine that generates code in multiple languages
        from a directed acyclic graph (DAG). Available languages are : Apache Beam
        (Python), Dask, Flink, Java Spark, Pandas and PySpark.
        """,
        version="0.0.1",
    )
    app.add_exception_handler(InternalError, internal_error_exception_handler)

    # Get metrics of API
    app.add_middleware(
        PrometheusMiddleware,
        app_name="low-code",
        prefix="low_code",
        buckets=[0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0],
        # ignore health endpoints in metrics
        skip_paths=["/health/liveness", "/health/readiness"],
        optional_metrics=[request_body_size, response_body_size],
    )

    # Filter out /metrics and /health
    logging.getLogger("uvicorn.access").addFilter(LogEndpointFilter())

    # Create route for metrics for prometheus to scrape
    app.add_route("/metrics", handle_metrics)
    app.include_router(dag.router)

    with TestClient(app) as client:
        yield client


@pytest.fixture(scope="session", autouse=True)
def set_env_variables(request):
    if request.config.getoption("--test_locally"):
        config = Config("test.env")
        _paths = {
            "code_path": join(os.getcwd(), config("CODE_FOLDER_PATH")),
            "result_path": join(os.getcwd(), config("RESULT_FOLDER_PATH")),
        }
    else:
        config = Config("prod.env")
        _paths = {
            "code_path": config("CODE_FOLDER_PATH"),
            "result_path": config("RESULT_FOLDER_PATH"),
        }
    _paths["test_locally"] = request.config.getoption("--test_locally")
    logger.debug(_paths)
    return _paths


@pytest.fixture
def generate_code(emulators, set_env_variables, test_client):
    def generate(dag, runtime):
        (
            read_dag(dag=dag)
            .inject(components=emulators)
            .generate_code(
                api=test_client,
                runtime=runtime,
                output_path=set_env_variables["code_path"],
            )
        )

    return generate


@pytest.fixture(scope="session", autouse=True)  # TODO : changer le scope pour module
def network():
    client = docker.from_env(timeout=180)
    client_containers = client.containers.list(all=True)
    print(f"Available images list: {client.images.list()}")
    for container in client_containers:
        try:
            container.remove(force=True)
        except Exception:
            logger.debug("Issue while trying to remove container %s", container)

    try:
        client.networks.get("graal_network").remove()
    except Exception:
        logger.debug("Issue while trying to remove network graal_systems")

    try:
        network = client.networks.create("graal_network", check_duplicate=True)
    except Exception as e:
        logger.debug(f"Couldn't create network graal_network: {e}")
    yield
    try:
        network.remove()
    except Exception as e:
        logger.debug(f"Couldn't remove network graal_network: {e}")


@pytest.fixture(scope="session")
def emulators():
    emulators = ComponentsList(
        AzureBlobSpec(),
        PostgreSpec(),
        MinioSpec(),
    )
    emulators.create()
    yield emulators
    emulators.delete()


@pytest.fixture(scope="class")
def pandas_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="graalsystems/python:3.9-release-2",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "pip install -r /mnt/code/requirements.txt",
                "python /mnt/code/src/code.py",
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="class")
def dask_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="graalsystems/dask:2023.5.0-py3.8-release-4",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "pip install -r /mnt/code/requirements.txt",
                "python /mnt/code/src/code.py",
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="class")
def pyspark_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="graalsystems/spark:python-3.3.1-release-3",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "pip install -r /mnt/code/requirements.txt",
                "pip install pyspark",
                "python3 /mnt/code/src/code.py",
                # "/opt/spark/bin/spark-submit /mnt/code/src/code.py"
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="class")
def java_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="maven:3.8.6-openjdk-11-slim",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "mvn clean install -f /mnt/code/pom.xml "
                "-Dmaven.repo.local=/mnt/mvn_local",
            ],
            local_maven_repo=request.config.getoption("--maven_local_repo"),
        ),
        RuntimeSpec(
            image="graalsystems/spark:3.3.1-release-3",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "/opt/spark/bin/spark-submit --master local[*] "
                "--class SparkPipeline /mnt/code/target/pipeline-1.0-SNAPSHOT.jar"
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="class")
def flink_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="maven:3.8.6-openjdk-11-slim",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "mvn clean install -f /mnt/code/pom.xml "
                "-Dmaven.repo.local=/mnt/mvn_local",
            ],
            local_maven_repo=request.config.getoption("--maven_local_repo"),
        ),
        RuntimeSpec(
            image="graalsystems/flink:1.17.1-release-1",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "/bin/sh -c 'mv -f /mnt/code/conf/flink-conf.yaml ./conf/flink-conf.yaml'",
                "./bin/start-cluster.sh",
                "./bin/flink run --class FlinkPipeline /mnt/code/target/pipeline-1.0-SNAPSHOT.jar",
                "./bin/stop-cluster.sh",
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="class")
def beam_runtimes(request, set_env_variables):
    request.cls.runtimes = ComponentsList(
        RuntimeSpec(
            image="graalsystems/beam:latest",
            test_locally=set_env_variables["test_locally"],
            commands=[
                "pip install -r /mnt/code/requirements.txt",
                "python /mnt/code/src/code.py",
            ],
        ),
    )
    request.cls.runtimes.create()
    yield
    request.cls.runtimes.delete()


@pytest.fixture(scope="function", autouse=True)
def delete_code(set_env_variables):
    yield
    for folder in [set_env_variables["code_path"], set_env_variables["result_path"]]:
        for filename in os.listdir(folder):
            file_path = os.path.join(folder, filename)
            try:
                if os.path.isfile(file_path) or os.path.islink(file_path):
                    os.unlink(file_path)
                elif os.path.isdir(file_path):
                    shutil.rmtree(file_path)
            except Exception as e:
                print("Failed to delete %s. Reason: %s" % (file_path, e))

    # for base_path in [join(CODE_FOLDER_PATH, "dask"), join(RESULT_FOLDER_PATH, "dask")]:
    #    try:
    #        shutil.rmtree(base_path)
    #        logger.debug(f"Removed existing {base_path} directory")
    #    except:
    #        logger.debug(f"No {base_path} directory found")


# @pytest.fixture()
# def delete_dirs():
#    dir_to_delete = []
#    yield dir_to_delete
#    for dir in dir_to_delete:
#        for base_path in [CODE_FOLDER_PATH, RESULT_FOLDER_PATH]:
#            try:
#                shutil.rmtree(join(base_path, dir))
#                print("")  # Just for pretty logs
#                logger.debug(f"Removed existing {join(base_path, dir)} directory")
#            except:
#                logger.debug(f"No {join(base_path, dir)} directory found")


# @pytest.fixture(scope="class")
# def delete_containers():
#    containers_to_delete = []
#    yield containers_to_delete
#    for container in containers_to_delete:
#        try:
#            logger.debug(f"Deleting Container {container.name}")
#            container.stop()
#            container.remove()
#        except Exception as e:
#            logger.debug(f"Couldn't delete container {container.name}: {e}")


# @pytest.fixture(scope="class")
# def delete_networks(delete_containers):
#    networks_to_delete = []
#    yield networks_to_delete
#    for network in networks_to_delete:
#        try:
#            network.reload()
#            for container in network.containers:
#                logger.debug(f"Disconnecting container {container.name} from network {network.name}")
#                network.disconnect(container=container, force=True)
#            logger.debug(f"Deleting Network {network.name}")
#            network.remove()
#        except Exception as e:
#            logger.debug(f"Couldn't delete network {network.name}: {e}")
