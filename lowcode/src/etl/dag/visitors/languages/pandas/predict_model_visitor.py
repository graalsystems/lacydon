# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch

from etl.dag.codegen import var
from etl.dag.schemas.tasks import PredictModelTask
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.pandas.buffer import Buffer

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
            Code for the Pandas model prediction.
        """
        model = var("model", task.dependency[0])
        self.buffer.logic.append("# Prediction on the test dataset").append(
            f"model_features = {model}.feature_names_in_  # find features"
        ).append(f"df_test = {var('df', task.dependency[1])}[model_features]").append(
            f"model_pred = {model}.predict(df_test)"
        ).append(f"{var('df', task.id)} = pd.DataFrame()").append(
            f"{var('df', task.id)}['model_prediction'] = model_pred"
        )
