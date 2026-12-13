# SPDX-License-Identifier: Apache-2.0
"""Boîte de temps d'une exécution : le jeton OAuth d'une connexion `http` n'est jamais renouvelé (ADR 0112)."""

from __future__ import annotations

import time
from collections.abc import Callable
from dataclasses import dataclass, field


@dataclass
class Deadline:
    """Échéance d'une étape : durée maximale ET expiration des jetons des sources.

    `expired()` répond vrai dès que la durée est écoulée, ou que l'un des jetons expire dans moins
    de `token_margin` secondes. `reason` dit laquelle des deux a joué (`time_box`,
    `token_expiring`), pour le résumé de l'exécution.
    """

    max_seconds: float
    token_expires_at: tuple[float, ...] = ()
    token_margin: float = 120.0
    clock: Callable[[], float] = time.time
    started: float = field(init=False)
    reason: str | None = field(default=None, init=False)

    def __post_init__(self) -> None:
        self.started = self.clock()

    def expired(self) -> bool:
        if self.reason is not None:
            return True
        now = self.clock()
        if self.max_seconds > 0 and now - self.started >= self.max_seconds:
            self.reason = "time_box"
        elif any(now >= exp - self.token_margin for exp in self.token_expires_at):
            self.reason = "token_expiring"
        return self.reason is not None

    def remaining(self) -> float:
        left = (
            [self.max_seconds - (self.clock() - self.started)]
            if self.max_seconds > 0
            else []
        )
        left += [
            exp - self.token_margin - self.clock() for exp in self.token_expires_at
        ]
        return min(left) if left else float("inf")
