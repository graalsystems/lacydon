# SPDX-License-Identifier: Apache-2.0
import os
from os.path import join

from tests.schema import E2EPaths

CODE_FOLDER_PATH = "/workspace/tmp-code/generated/"
RESULT_FOLDER_PATH = "/workspace/tmp-code/result/"
CODE_FOLDER_PATH_LOCAL = join(os.getcwd(), "tests/e2e/output/code_generated/")
RESULT_FOLDER_PATH_LOCAL = join(os.getcwd(), "tests/e2e/output/code_result/")
DAG_FOLDER_PATH = "tests/e2e/resources/dags/"
DATA_FOLDER_PATH = "tests/e2e/resources/data/base/"
DATA_REF_PATH = "tests/e2e/resources/data/reference/"
MINIO_CONTAINER_NAME = "minio-container"
SQL_CONTAINER_NAME = "sql-container"

E2E_PATHS = E2EPaths(
    code=CODE_FOLDER_PATH,
    results=RESULT_FOLDER_PATH,
    data=join(os.getcwd(), DATA_FOLDER_PATH),
)

E2E_PATHS_LOCAL = E2EPaths(
    code=CODE_FOLDER_PATH_LOCAL,
    results=RESULT_FOLDER_PATH_LOCAL,
    data=join(os.getcwd(), DATA_FOLDER_PATH),
)
