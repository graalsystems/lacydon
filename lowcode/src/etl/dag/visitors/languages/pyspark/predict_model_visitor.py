# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch

from etl.dag.codegen import var
from etl.dag.schemas.tasks import PredictModelTask
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.pyspark.buffer import Buffer

logger = logging.getLogger(__name__)


class PredictModelVisitor(IntVisitor):
    def __init__(self):
        logger.info("Initializing PredictModelVisitor")
        self.buffer = Buffer()

    @dispatch(PredictModelTask)  # type: ignore[no-redef]
    def visit(self, task: PredictModelTask):
        """Perform a prediction of a ML task.

        Parameters
        ----------
        task : PredictModelTask

        Returns
        -------
        str
            Code for the PySpark model prediction.
        """
        model_df = var("df", task.dependency[0])
        self.buffer.logic.append(
            f"{model_df} = assembler.transform({var('df', task.dependency[1])})"
        )
        self.buffer.logic.append("# Prediction on the test dataset").append(
            f"model_pred = {var('model', task.dependency[0])}.transform({model_df})"
        ).append(
            f"{var('df', task.id)} = model_pred.select('prediction')"
            f".withColumnRenamed('prediction', 'model_prediction')"
        )
        # .append(
        #     f"df_{task.id} = df_{task.dependency[1]}.withColumn("
        #     f"colName='{task.params.predict_column_name}', "
        #     f"col=model_pred['prediction']"
        #     # f"col=col(model_pred['prediction'])"
        #     # f"col='prediction'"
        #     f")"
        # )
        # self.buffer.modules.append("from pyspark.sql.functions import col")
