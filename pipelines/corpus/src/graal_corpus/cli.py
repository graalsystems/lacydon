# SPDX-License-Identifier: Apache-2.0
"""Enveloppe commune des étapes : réglages, journal, résumé JSON, codes de sortie.

Codes : 0 terminé (y compris arrêté proprement par la boîte de temps, `complete: false`) ;
1 erreur d'exécution ou d'authentification ; 2 configuration ; 3 dérive détectée (`verify`) ;
75 conteneur verrouillé par un autre run.
"""

from __future__ import annotations

import json
import sys
from collections.abc import Callable, Sequence
from typing import Any

from graal_corpus.httpapi import ApiError
from graal_corpus.records import SourceError
from graal_corpus.runtime import LockedError, Runtime, configure_logging, log_event
from graal_corpus.settings import ConfigError, Settings

StageFn = Callable[[Runtime], dict[str, Any]]


def run_stage(
    stage: str,
    fn: StageFn,
    argv: Sequence[str] | None = None,
    *,
    runtime: Runtime | None = None,
    needs_target: bool = True,
) -> int:
    configure_logging()
    try:
        rt = runtime
        if rt is None:
            settings = Settings.from_env(argv)
            if needs_target:
                settings.require_target()
            rt = Runtime.from_settings(settings)
        summary = fn(rt)
    except ConfigError as err:
        log_event("config_error", stage=stage, error=str(err))
        print(json.dumps({"stage": stage, "error": str(err), "exit_code": 2}))
        return 2
    except LockedError as err:
        log_event("locked", stage=stage, error=str(err))
        print(json.dumps({"stage": stage, "error": str(err), "exit_code": 75}))
        return 75
    except (ApiError, SourceError) as err:
        log_event("failed", stage=stage, error=str(err))
        print(json.dumps({"stage": stage, "error": str(err), "exit_code": 1}))
        return 1
    code = int(summary.get("exit_code", 0))
    print(json.dumps(summary, sort_keys=True, ensure_ascii=False))
    sys.stdout.flush()
    return code
