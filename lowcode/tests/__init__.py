# SPDX-License-Identifier: Apache-2.0
# The `etl` package is installed by `uv sync` (editable mode): no more need to
# tinker with `sys.path` to reach `src/`. The tests import `etl.*`, not
# `src.etl.*`, otherwise the pydantic models exist twice and a
# `patch("src.etl…")` does not touch the application actually served.
