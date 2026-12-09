# SPDX-License-Identifier: Apache-2.0
from typing import Annotated, Literal, Optional, Union

from pydantic import BaseModel, Field, RootModel

from etl.dag.schemas.dag import Dag
from etl.dag.schemas.enums import ActionType, LanguageType


class ValidityAction(BaseModel):
    """Validity Request."""

    type: Literal[ActionType.VALIDITY_CHECK] = Field(default=ActionType.VALIDITY_CHECK)
    language: Optional[LanguageType] = None
    dag: Dag


class CodeAction(BaseModel):
    """Code generation Request."""

    type: Literal[ActionType.CODE] = Field(default=ActionType.CODE)
    language: LanguageType
    dag: Dag


class Action(
    RootModel[Annotated[Union[ValidityAction, CodeAction], Field(discriminator="type")]]
):
    """Actions on the DAG.

    pydantic 2 : `__root__` a disparu au profit de `RootModel`. L'accès se fait
    par `.root` (voir `dag/router.py`). Le JSON sur le fil est INCHANGÉ.
    """
