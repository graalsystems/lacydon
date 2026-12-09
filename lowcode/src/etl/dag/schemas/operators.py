# SPDX-License-Identifier: Apache-2.0
from typing import Annotated, ForwardRef, List, Literal, Optional, Union

from pydantic import BaseModel, ConfigDict, Field

from etl.dag.schemas.enums import LogicalOperatorType, RelationalOperatorType
from etl.dag.visitors.interfaces import IntVisitor


class LogicalOperator(BaseModel):
    """Define a logical operator for filtering a dataset.

    Attributes
    ----------
    type : str
        Type of filter (OR, AND, NOT).

    Methods
    -------
    accept(visitor)
        Enables the visitor to visit the task.
    """

    type: str = Field(
        description="Type of logical operator for filter.", title="Logical operator"
    )

    def accept(self, visitor: IntVisitor):
        """Visit a filter task using a specified visitor.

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


class RelationalOperator(BaseModel):
    """
    Define a relational operator (GREATER, LESS, EQUAL ...) for filtering
    a dataset.

    Attributes
    ----------
    left : str
        Left side of the filter.
    right : str
        Right side of the filter.

    Methods
    -------
    accept(visitor)
        Enables the visitor to visit the task.
    values()
        Raw values of the right side, as a list of strings.

    Notes
    -----
    Les valeurs sont rendues BRUTES : c'est au visiteur de les émettre par
    `etl.dag.codegen` (`py_value`, `java_value`). L'ancien `concat()` les
    entourait lui-même d'apostrophes sans échappement
    (`yield v if v.isdecimal() else f"'{v}'"`) : c'était la source de
    l'injection mesurée par la revue du 2026-09-27 (C2 b).

    `coerce_numbers_to_str` rétablit ce que pydantic 1 faisait sans le dire :
    un `"right": 10` JSON devient `"10"`. Sans lui, le DAG de référence
    `tests/e2e/resources/dags/filter.json` est refusé depuis le passage à
    pydantic 2.
    """

    model_config = ConfigDict(coerce_numbers_to_str=True)

    left: str = Field(description="Left operator for filter.", title="Left operator")
    right: str = Field(description="Right operator for filter.", title="Right operator")

    def accept(self, visitor: IntVisitor):
        """Visit a filter task using a specified visitor.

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

    def values(self) -> List[str]:
        """Raw values of the right side of the filter.

        Returns
        -------
        list of str
            `right` itself if it is a list, `[right]` otherwise, `[]` if absent.
        """
        if self.right is None:
            return []
        return list(self.right) if isinstance(self.right, list) else [self.right]


class EqualFilter(RelationalOperator):
    """Filter values that are exactly equal to a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.EQUAL] = Field(
        default=RelationalOperatorType.EQUAL,
        description="Operator for EQUAL filter.",
        title="EQUAL filter",
    )


class NotEqualFilter(RelationalOperator):
    """Filter values that are not equal to a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.NOT_EQUAL] = Field(
        default=RelationalOperatorType.NOT_EQUAL,
        description="Operator for NOT EQUAL filter.",
        title="NOT EQUAL filter",
    )


class LikeFilter(RelationalOperator):
    """Filter values that contain a sub-string.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.LIKE] = Field(
        default=RelationalOperatorType.LIKE,
        description="Operator for LIKE filter.",
        title="LIKE filter",
    )


class LessThanFilter(RelationalOperator):
    """Filter values that are smaller than a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.LESS_THAN] = Field(
        default=RelationalOperatorType.LESS_THAN,
        description="Operator for LESS THAN filter.",
        title="LESS THAN filter",
    )


class LessOrEqualThanFilter(RelationalOperator):
    """Filter values that are smaller or equal to a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.LESS_OR_EQUAL] = Field(
        default=RelationalOperatorType.LESS_OR_EQUAL,
        description="Operator for LESS OR EQUAL filter.",
        title="LESS OR EQUAL filter",
    )


class GreaterThanFilter(RelationalOperator):
    """Filter values that are greater than a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.GREATER_THAN] = Field(
        default=RelationalOperatorType.GREATER_THAN,
        description="Operator for GREATER THAN filter.",
        title="GREATER THAN filter",
    )


class GreaterOrEqualThanFilter(RelationalOperator):
    """Filter values that are greater or equal to a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.GREATER_OR_EQUAL] = Field(
        default=RelationalOperatorType.GREATER_OR_EQUAL,
        description="Operator for GREATER OR EQUAL filter.",
        title="GREATER OR EQUAL filter",
    )


class NotNullFilter(RelationalOperator):
    """Filter values that are not null.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    right : str
        Optional value for right side of the filter.
    """

    type: Literal[RelationalOperatorType.NOT_NULL] = Field(
        default=RelationalOperatorType.NOT_NULL,
        description="Operator for NOT NULL filter.",
        title="NOT NULL filter",
    )
    right: Optional[str] = None


class InFilter(RelationalOperator):
    """Filter values that are in a list or a string.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    """

    type: Literal[RelationalOperatorType.IN] = Field(
        default=RelationalOperatorType.IN,
        description="Operator for IN list/range filter.",
        title="IN list/range filter",
    )
    right: Union[str, List[str]]


class BetweenFilter(RelationalOperator):
    """Filter values that are in a range/between two values.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    right : list
        Values below and above: exactly two.
    """

    type: Literal[RelationalOperatorType.BETWEEN] = Field(
        default=RelationalOperatorType.BETWEEN,
        description="Operator for BETWEEN filter (range).",
        title="BETWEEN filter",
    )
    right: List[str] = Field(min_length=2, max_length=2)


AndFilter_ = ForwardRef("AndFilter")
OrFilter_ = ForwardRef("OrFilter")
NotFilter_ = ForwardRef("NotFilter")

# Plus de `str` nu dans l'union : une condition « chaîne » n'était émise par
# aucun visiteur (AttributeError, donc 400) — c'est désormais un 422 explicite.
union_filter = Annotated[
    Union[
        GreaterOrEqualThanFilter,
        LessOrEqualThanFilter,
        GreaterThanFilter,
        NotEqualFilter,
        LessThanFilter,
        NotNullFilter,
        BetweenFilter,
        EqualFilter,
        LikeFilter,
        InFilter,
        NotFilter_,
        OrFilter_,
        AndFilter_,
    ],
    Field(discriminator="type"),
]


class NotFilter(LogicalOperator):
    """Filter values that are not equal to a given value.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    condition : union_filter
        Union of all relational filters.
    """

    type: Literal[LogicalOperatorType.NOT] = Field(
        default=LogicalOperatorType.NOT,
        description="Operator for NOT filter.",
        title="NOT filter",
    )
    condition: union_filter = Field(
        description="Condition for NOT filter.", title="NOT condition"
    )


class OrFilter(LogicalOperator):
    """Filter values that verify at least one condition.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    conditions : union_filter
        Union of all relational filters.
    """

    type: Literal[LogicalOperatorType.OR] = Field(
        default=LogicalOperatorType.OR,
        description="Operator for OR filter.",
        title="OR filter",
    )
    conditions: List[union_filter] = Field(
        min_length=1, description="Condition for OR filter.", title="OR condition"
    )


class AndFilter(LogicalOperator):
    """Filter values that verify all conditions.

    Attributes
    ----------
    type : RelationalOperatorType
        Type of the filter.
    conditions : union_filter
        Union of all relational filters.
    """

    type: Literal[LogicalOperatorType.AND] = Field(
        default=LogicalOperatorType.AND,
        description="Operator for AND filter.",
        title="AND filter",
    )
    conditions: List[union_filter] = Field(
        min_length=1, description="Condition for AND filter.", title="AND condition"
    )


NotFilter.model_rebuild()
OrFilter.model_rebuild()
AndFilter.model_rebuild()
