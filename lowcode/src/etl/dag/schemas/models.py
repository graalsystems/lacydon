# SPDX-License-Identifier: Apache-2.0
from typing import List, Literal

from pydantic import BaseModel, Field

from etl.dag.schemas.enums import ModelType
from etl.dag.visitors.interfaces import IntVisitor


class Model(BaseModel):
    """Define a logical operator for train a model.

    Attributes
    ----------
    type : str
        Type of model (Random Forest, ...).

    Methods
    -------
    accept(visitor)
        Enables the visitor to visit the task.
    """

    model: str = Field(
        description="Type of model operator for filter.", title="Logical operator"
    )

    def accept(self, visitor: IntVisitor):
        """Visit a train model task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        return visitor.visit(self)


class RandomForest(Model):
    model: Literal[ModelType.RANDOM_FOREST] = Field(
        default=ModelType.RANDOM_FOREST,
        description="Random Forest model.",
        title="model type",
    )
    test_size: float = Field(
        description="Represent the proportion of the dataset"
        " to include in the test split. [0, 1.0]",
        title="The test size",
    )
    predict_column: str = Field(
        description="The column of the dataset to predict.", title="Column predict"
    )
    features_column: List[str] = Field(
        description="The features columns .", title="Features columns"
    )
    number_trees: int = Field(
        description="The number of trees in the forest.", title="Number of trees"
    )
    max_depth: int = Field(
        description="The maximum depth of the tree.", title="maximum depth"
    )
    seed: int = Field(
        default=42,
        description="Seed to set in order to have reproducible results.",
        title="Model random state",
    )
