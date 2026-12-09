# SPDX-License-Identifier: Apache-2.0
# Le paquet `etl` est installé par `uv sync` (mode éditable) : plus besoin de
# bricoler `sys.path` pour atteindre `src/`. Les tests importent `etl.*`, pas
# `src.etl.*` — sinon les modèles pydantic existent en double exemplaire et un
# `patch("src.etl…")` ne touche pas l'application réellement servie.
