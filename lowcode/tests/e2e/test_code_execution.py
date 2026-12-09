# SPDX-License-Identifier: Apache-2.0
import logging.config

import pandas as pd
import pytest
from starlette.config import Config

from tests.utils import BaseTest, read_results

config = Config(".env")
# Les tests ne sont pas lancés depuis src
LOG_CONFIG = config("LOG_CONFIG", default="src/etl/logging.conf")
# logging.config.fileConfig(fname=LOG_CONFIG, disable_existing_loggers=False)
logger = logging.getLogger(__name__)


@pytest.mark.usefixtures("pandas_runtimes")
class TestPandas(BaseTest):
    @pytest.mark.pandas
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param("agg_multiples", id="agg_multiples"),
            pytest.param("count", id="count"),
            pytest.param("distinct", id="distinct"),
            pytest.param("drop", id="drop"),
            pytest.param("filter", id="filter"),
            pytest.param("header", id="header"),
            pytest.param("join", id="join"),
            pytest.param("long_dag", id="long_dag"),
            pytest.param("max", id="max"),
            pytest.param("mean", id="mean"),
            pytest.param("min", id="min"),
            pytest.param("multi_input", id="multi_input"),
            pytest.param("sum", id="sum"),
            pytest.param("order", id="order"),
            pytest.param("rename", id="rename"),
            pytest.param("local_con", id="local_con"),
            pytest.param("s3_con", id="s3_con"),
            pytest.param("azure_con", id="azure_con"),
            pytest.param("sql_con", id="sql_con"),
            pytest.param("predict_model", id="predict_model"),
            pytest.param("model_save_load", id="model_save_load"),
        ],
    )
    def test_e2e_pandas(self, dag, generate_code, set_env_variables):
        """Perform E2E tests for Pandas."""
        logger.debug(f"Running tests on {dag} with Pandas")

        # GIVEN
        generate_code(dag=dag, runtime="pandas")

        # WHEN
        self.runtimes.execute_code()
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN
        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )


@pytest.mark.usefixtures("pyspark_runtimes")
class TestPyspark(BaseTest):
    @pytest.mark.pyspark
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param(
                "agg_multiples", id="agg_multiples", marks=pytest.mark.pyspark1
            ),
            pytest.param("count", id="count", marks=pytest.mark.pyspark1),
            pytest.param("distinct", id="distinct", marks=pytest.mark.pyspark1),
            pytest.param("drop", id="drop", marks=pytest.mark.pyspark1),
            pytest.param("filter", id="filter", marks=pytest.mark.pyspark1),
            pytest.param("header", id="header", marks=pytest.mark.pyspark1),
            pytest.param("join", id="join", marks=pytest.mark.pyspark1),
            pytest.param("long_dag", id="long_dag", marks=pytest.mark.pyspark1),
            pytest.param("max", id="max", marks=pytest.mark.pyspark1),
            pytest.param("mean", id="mean", marks=pytest.mark.pyspark1),
            pytest.param("min", id="min", marks=pytest.mark.pyspark2),
            pytest.param("multi_input", id="multi_input", marks=pytest.mark.pyspark2),
            pytest.param("sum", id="sum", marks=pytest.mark.pyspark2),
            pytest.param("order", id="order", marks=pytest.mark.pyspark2),
            pytest.param(
                "predict_model", id="predict_model_pyspark", marks=pytest.mark.pyspark2
            ),
            pytest.param("rename", id="rename", marks=pytest.mark.pyspark2),
            pytest.param("local_con", id="local_con", marks=pytest.mark.pyspark2),
            pytest.param("s3_con", id="s3_con", marks=pytest.mark.pyspark2),
            pytest.param("azure_con", id="azure_con", marks=pytest.mark.pyspark2),
            pytest.param("sql_con", id="sql_con", marks=pytest.mark.pyspark2),
            pytest.param(
                "model_save_load", id="model_save_load", marks=pytest.mark.pyspark2
            ),
        ],
    )
    def test_e2e_pyspark(self, dag, generate_code, set_env_variables):
        """Perform E2E tests for PySpark."""
        logger.debug(f"Running tests on {dag} with Pyspark")

        # GIVEN
        generate_code(dag=dag, runtime="pyspark")

        # WHEN
        self.runtimes.execute_code()
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN

        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )


@pytest.mark.usefixtures("java_runtimes")
class TestJava(BaseTest):
    @pytest.mark.java
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param("agg_multiples", id="agg_multiples", marks=pytest.mark.java1),
            pytest.param("count", id="count", marks=pytest.mark.java1),
            pytest.param("distinct", id="distinct", marks=pytest.mark.java1),
            pytest.param("drop", id="drop", marks=pytest.mark.java1),
            pytest.param("filter", id="filter", marks=pytest.mark.java1),
            pytest.param("header", id="header", marks=pytest.mark.java1),
            pytest.param("join", id="join", marks=pytest.mark.java1),
            pytest.param("long_dag", id="long_dag", marks=pytest.mark.java1),
            pytest.param("max", id="max", marks=pytest.mark.java1),
            pytest.param("mean", id="mean", marks=pytest.mark.java2),
            pytest.param("min", id="min", marks=pytest.mark.java2),
            pytest.param("multi_input", id="multi_input", marks=pytest.mark.java2),
            pytest.param("sum", id="sum", marks=pytest.mark.java2),
            pytest.param("order", id="order", marks=pytest.mark.java2),
            pytest.param("rename", id="rename", marks=pytest.mark.java2),
            pytest.param("local_con", id="local_con", marks=pytest.mark.java2),
            pytest.param("s3_con", id="s3_con", marks=pytest.mark.java2),
            pytest.param("azure_con", id="azure_con", marks=pytest.mark.java2),
            pytest.param("sql_con", id="sql_con", marks=pytest.mark.java2),
        ],
    )
    def test_e2e_java(self, dag, generate_code, set_env_variables):
        logger.debug(f"Running tests on {dag} with Java")

        # GIVEN
        generate_code(dag=dag, runtime="java")

        # WHEN
        self.runtimes.execute_code()
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN

        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )


@pytest.mark.usefixtures("dask_runtimes")
class TestDask(BaseTest):
    @pytest.mark.dask
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param("agg_multiples", id="agg_multiples"),
            pytest.param("count", id="count"),
            pytest.param("distinct", id="distinct"),
            pytest.param("drop", id="drop"),
            pytest.param("filter", id="filter"),
            pytest.param("header", id="header"),
            pytest.param("join", id="join"),
            pytest.param("long_dag", id="long_dag"),
            pytest.param("max", id="max"),
            pytest.param("mean", id="mean"),
            pytest.param("min", id="min"),
            pytest.param("multi_input", id="multi_input"),
            pytest.param("sum", id="sum"),
            pytest.param("order", id="order"),
            pytest.param("rename", id="rename"),
            pytest.param("local_con", id="local_con"),
            pytest.param("s3_con", id="s3_con"),
            pytest.param("azure_con", id="azure_con"),
            pytest.param("sql_con", id="sql_con"),
        ],
    )
    def test_e2e_dask(self, dag, generate_code, set_env_variables):
        # logger.debug(f"Available docker images: {self.client.images.list()}")
        logger.debug(f"Running tests on {dag} with Dask")

        # GIVEN
        generate_code(dag=dag, runtime="dask")

        # WHEN
        self.runtimes.execute_code()
        # logger.debug(os.listdir(RESULT_FOLDER_PATH))
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN

        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )


@pytest.mark.usefixtures("flink_runtimes")
class TestFlink(BaseTest):
    @pytest.mark.flink
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param("agg_multiples", id="agg_multiples", marks=pytest.mark.flink1),
            pytest.param("count", id="count", marks=pytest.mark.flink1),
            pytest.param("distinct", id="distinct", marks=pytest.mark.flink1),
            pytest.param("drop", id="drop", marks=pytest.mark.flink1),
            pytest.param("filter", id="filter", marks=pytest.mark.flink1),
            # pytest.param("header", id="header", marks=pytest.mark.flink2),
            pytest.param("join", id="join", marks=pytest.mark.flink2),
            pytest.param("long_dag", id="long_dag"),
            pytest.param("max", id="max", marks=pytest.mark.flink2),
            pytest.param("mean", id="mean", marks=pytest.mark.flink2),
            pytest.param("min", id="min", marks=pytest.mark.flink2),
            pytest.param("multi_input", id="multi_input"),
            pytest.param("sum", id="sum", marks=pytest.mark.flink3),
            pytest.param("order", id="order", marks=pytest.mark.flink3),
            pytest.param("rename", id="rename", marks=pytest.mark.flink3),
            pytest.param("local_con", id="local_con", marks=pytest.mark.flink3),
            pytest.param("s3_con", id="s3_con", marks=pytest.mark.flink3),
            pytest.param("azure_con", id="azure_con"),
            pytest.param("sql_con", id="sql_con", marks=pytest.mark.flink2),
        ],
    )
    def test_e2e_flink(self, dag, generate_code, set_env_variables):
        logger.debug(f"Running tests on {dag} with Flink")

        # GIVEN
        generate_code(dag=dag, runtime="flink")

        # WHEN
        self.runtimes.execute_code()
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN

        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )


@pytest.mark.usefixtures("beam_runtimes")
class TestBeam(BaseTest):
    @pytest.mark.beam
    @pytest.mark.parametrize(
        "dag",
        [
            pytest.param("agg_multiples", id="agg_multiples"),
            pytest.param("count", id="count"),
            pytest.param("distinct", id="distinct"),
            pytest.param("drop", id="drop"),
            pytest.param("filter", id="filter"),
            pytest.param("header", id="header"),
            pytest.param("join", id="join"),
            pytest.param("long_dag", id="long_dag"),
            pytest.param("max", id="max"),
            pytest.param("mean", id="mean"),
            pytest.param("min", id="min"),
            pytest.param("multi_input", id="multi_input"),
            pytest.param("sum", id="sum"),
            # pytest.param("order", id="order"),
            pytest.param("rename", id="rename"),
            pytest.param("local_con", id="local_con"),
            pytest.param("s3_con", id="s3_con"),
            # pytest.param("azure_con", id="azure_con"),
            # pytest.param("sql_con", id="sql_con"),
        ],
    )
    def test_e2e_beam(self, dag, generate_code, set_env_variables):
        logger.debug(f"Running tests on {dag} with Beam")

        # GIVEN
        generate_code(dag=dag, runtime="beam")

        # WHEN
        self.runtimes.execute_code()
        df_reference, df_check = read_results(
            dag=dag,
            result_folder_path=set_env_variables["result_path"],
        )

        # THEN

        logger.debug("Comparing the output file with its reference")
        pd.testing.assert_frame_equal(
            left=df_reference,
            right=df_check,
            rtol=0.005,
        )
