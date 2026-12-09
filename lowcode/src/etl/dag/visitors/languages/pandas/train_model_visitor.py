# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_list, py_literal, py_str, var
from etl.dag.schemas.models import RandomForest
from etl.dag.schemas.tasks import TrainModelTask
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.pandas.buffer import Buffer

logger = logging.getLogger(__name__)


class TrainModelVisitor(IntVisitor):
    """Pandas visitor for training a ML model."""

    def __init__(self, task: TrainModelTask):
        logger.info("Initializing PandasTrainModelVisitor")
        self.buffer = Buffer()
        self.task = task

    @dispatch(RandomForest)
    def visit(self, model: RandomForest):
        """Return code for a Random forest classifier."""
        self.buffer.logic.append(
            "# Implementing a RandomForestClassifier model"
        ).append(
            f"x_columns = {var('df', self.task.dependency[0])}"
            f"[{py_list(model.features_column)}]"
        ).append(
            f"y_column = {var('df', self.task.dependency[0])}"
            f"[{py_str(model.predict_column)}]"
        ).append(
            f"X_train, X_test, y_train, y_test = train_test_split("
            f"x_columns, y_column, "
            f"test_size={py_literal(model.test_size)}, "
            f"random_state={py_literal(model.seed)}"
            f")"
        )

        # random forest model creation
        self.buffer.logic.append("# Random forest classifier").append(
            f"{var('model', self.task.id)} = RandomForestClassifier("
            f"n_estimators={py_literal(model.number_trees)}, "
            f"max_depth={py_literal(model.max_depth)}, "
            f"random_state={py_literal(model.seed)}"
            f")"
        )
        self.buffer.logic.append(f"{var('model', self.task.id)}.fit(X_train, y_train)")

        # predictions
        self.buffer.logic.append("# Model prediction").append(
            f"y_pred_test = {var('model', self.task.id)}.predict(X_test)"
        )

        # View accuracy score
        self.buffer.logic.append("# Metrics").append(
            "print(f'accuracy_score: {accuracy_score(y_test, y_pred_test)}') "
            "# accurracy is automatically printed"
        )

        self.buffer.modules.append(
            "from sklearn.ensemble import RandomForestClassifier"
        )
