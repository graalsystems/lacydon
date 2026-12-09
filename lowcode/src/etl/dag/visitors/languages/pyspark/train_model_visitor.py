# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_list, py_literal, py_str, var
from etl.dag.schemas.models import RandomForest
from etl.dag.schemas.tasks import TrainModelTask
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.pyspark.buffer import Buffer

logger = logging.getLogger(__name__)


class TrainModelVisitor(IntVisitor):
    def __init__(self, task: TrainModelTask):
        logger.info("Initializing PySparkTrainModelVisitor")
        self.buffer = Buffer()
        self.task = task

    @dispatch(RandomForest)
    def visit(self, model: RandomForest):
        # Import ML modules
        self.buffer.modules.append("from pyspark.ml.feature import VectorAssembler")
        self.buffer.modules.append(
            "from pyspark.ml.classification import RandomForestClassifier"
        )
        self.buffer.modules.append(
            "from pyspark.ml.evaluation import MulticlassClassificationEvaluator"
        )
        # Assemble all the columns in a Vector
        self.buffer.logic.append(f"inputCols = {py_list(model.features_column)}")
        self.buffer.logic.append(
            "assembler = VectorAssembler(inputCols=inputCols, outputCol='features')"
        )
        self.buffer.logic.append(
            f"{var('df', self.task.id)} = "
            f"assembler.transform({var('df', self.task.dependency[0])})"
        )
        # Train Test Split
        self.buffer.logic.append(
            f"train, test = {var('df', self.task.id)}.randomSplit("
            f"{py_literal([1 - model.test_size, model.test_size])}"
            f")"
        )
        # Train Random Forest Classifier
        self.buffer.logic.append(
            f"rf = RandomForestClassifier("
            f"featuresCol='features', labelCol={py_str(model.predict_column)}, "
            f"maxDepth={py_literal(model.max_depth)}, "
            f"numTrees={py_literal(model.number_trees)}"
            f")"
        ).append(f"rf.setSeed({py_literal(model.seed)})").append(
            f"{var('model', self.task.id)} = rf.fit(train)"
        ).append(f"predictions = {var('model', self.task.id)}.transform(test)").append(
            "print(predictions)"
        )
        # Evaluation of the code
        self.buffer.logic.append(
            f"evaluator = MulticlassClassificationEvaluator("
            f"labelCol={py_str(model.predict_column)}, predictionCol='prediction'"
            f")"
        )
        self.buffer.logic.append("accuracy = evaluator.evaluate(predictions)")
        self.buffer.logic.append("""print("Accuracy = %s" % (accuracy))""")
