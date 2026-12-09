# SPDX-License-Identifier: Apache-2.0
# import pytest
import logging
import os
import re
from os.path import join
from pathlib import Path

import pandas as pd
import pydantic

from etl.dag.schemas.dag import Dag
from tests.config import DAG_FOLDER_PATH, DATA_REF_PATH

logger = logging.getLogger(__name__)


class BaseTest:
    pass


def read_dag(dag: str):
    return pydantic.parse_file_as(
        path=join(DAG_FOLDER_PATH, dag) + ".json",
        type_=Dag,
    )


def get_csv_result_path(result_folder_path: str):
    results_path = join(result_folder_path, "data")  # , self.dag)

    if Path(f"{results_path}.csv-00000-of-00001").is_file():
        return f"{results_path}.csv-00000-of-00001"
    elif Path(f"{results_path}.csv").is_file():
        return f"{results_path}.csv"
    else:
        filenames = os.listdir(f"{results_path}.csv")
        pattern = (
            r"([a-zA-Z_0-9\-]*\.csv$|[a-zA-Z_0-9\-]*\.csv-00000-of-00001$|"
            r"[a-zA-Z_0-9\-]*task-0-file-0$|[a-zA-Z_0-9\-]*\.part$)"
        )

        path_list = [filename for filename in filenames if re.match(pattern, filename)]
        logger.debug(f"Reference and output paths: {path_list}")
        return os.path.join(f"{results_path}.csv", path_list[0])


def get_parquet_result_path(result_folder_path: str):
    results_path = join(result_folder_path, "data")  # self.dag)

    if Path(f"{results_path}.parquet-00000-of-00001").is_file():
        return f"{results_path}.parquet-00000-of-00001"
    return f"{results_path}.parquet"


def get_write_format(result_folder_path: str):
    discovery_path = join(result_folder_path)
    list_paths = os.listdir(discovery_path)
    filenames = [file for file in list_paths if re.search("data", file)]
    print(f"File or folder name: {filenames}")
    if re.search(r"\.csv", filenames[0]):
        return "csv"
    elif re.search(r"\.parquet", filenames[0]):
        return "parquet"
    else:
        raise Exception(f"Unexpected file format for path {discovery_path}")


def read_results(dag: str, result_folder_path: str):
    write_format = get_write_format(result_folder_path)

    if write_format == "csv":
        df_check, df_reference = (
            pd.read_csv(
                get_csv_result_path(result_folder_path),
                header=None,
            ),
            pd.read_csv(
                join(DATA_REF_PATH, "csv", f"{dag}.csv"),
                header=None,
                on_bad_lines="skip",
            ),
        )
    else:
        df_check, df_reference = (
            pd.read_parquet(get_parquet_result_path(result_folder_path)),
            pd.read_parquet(join(DATA_REF_PATH, "parquet", f"{dag}.parquet")),
        )

    df_reference = df_reference.sort_values(
        by=df_reference.columns.tolist(),
    ).reset_index(drop=True)
    df_check = df_check.sort_values(
        by=df_check.columns.tolist(),
    ).reset_index(
        drop=True,
    )

    return df_reference, df_check
