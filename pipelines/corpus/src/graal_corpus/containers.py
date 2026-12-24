# SPDX-License-Identifier: Apache-2.0
"""Lists the containers of a source (Confluence spaces, libraries of a SharePoint site).

Used to fill the `containers` input of the workflow (`for_each`):

    python -m graal_corpus.containers target=confluence
    python -m graal_corpus.containers target=sharepoint site=<siteId>

Writes on standard output a JSON array of `<source>/<container>`.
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
                "CORPUS_SOURCE (or target=<source>) must be confluence or sharepoint"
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
