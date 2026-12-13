# SPDX-License-Identifier: Apache-2.0
"""Liste les conteneurs d'une source (espaces Confluence, bibliothèques d'un site SharePoint).

Sert à remplir l'entrée `containers` du workflow (`for_each`) :

    python -m graal_corpus.containers target=confluence
    python -m graal_corpus.containers target=sharepoint site=<siteId>

Écrit sur la sortie standard un tableau JSON de `<source>/<conteneur>`.
"""

from __future__ import annotations

import json
import sys
from collections.abc import Sequence

from graal_corpus.runtime import Runtime, configure_logging
from graal_corpus.settings import ConfigError, Settings


def main(argv: Sequence[str] | None = None) -> int:
    configure_logging()
    try:
        settings = Settings.from_env(argv)
        if settings.source not in {"confluence", "sharepoint"}:
            raise ConfigError(
                "CORPUS_SOURCE (ou target=<source>) doit valoir confluence ou sharepoint"
            )
        rt = Runtime.from_settings(settings)
        source, _, _ = rt.build_source()
        if settings.source == "sharepoint":
            site = settings.env.get("CORPUS_SITE", "")
            found = source.list_containers(site)
        else:
            found = source.list_containers()
    except ConfigError as err:
        print(json.dumps({"error": str(err)}))
        return 2
    print(json.dumps([f"{settings.source}/{c}" for c in found]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
