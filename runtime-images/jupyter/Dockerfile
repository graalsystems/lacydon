# SPDX-License-Identifier: Apache-2.0
# jupyter: notebook workspace (replaces docker.io/graalsystems/jupyter; §4.2 of
# docs/design/run-orchestrator.md). The legacy scheduler overrides neither command nor args (it
# relies on start-notebook.py); the orchestrator passes as args
# `start-notebook.py --ServerApp.ip=127.0.0.1 --ServerApp.base_url=/w/<id>/ --IdentityProvider.token=''`.
#
# Conventions (runtime-images/README.md):
# - uid 10001, gid 100 (`users`): the ONLY gid exception of the folder. docker-stacks shares
#   $HOME and $CONDA_DIR through the `users` group (setgid bit); the uid is renumbered and
#   this group kept rather than breaking the upstream mechanism (see the jupyter section of the README);
# - PID 1 = /usr/bin/tini -g (§6.4), then docker-stacks' start.sh: ENTRYPOINT made
#   explicit here (it was inherited from the base, invisible when reading this file);
# - tini and curl are Ubuntu 26.04 packages of the base, frozen by its digest: their
#   versions are CHECKED at build (outright failure if the base changes);
# - pip additions through a hashed lock (requirements.lock), --no-deps: nothing else.
# Smoke: smoke.sh.
# Base 2026-11-02 (checked on 2026-11-07): Ubuntu 26.04, Python 3.13.18. It fixes on its own what
# the image was fixing on the 2026-09-21 base (certifi, pillow, pip, linux-libc-dev) and what had
# appeared in it since (Brotli CVE-2026-111497, zip crate of py-rattler CVE-2026-115905): see requirements.in.
FROM quay.io/jupyter/scipy-notebook:2026-11-02@sha256:a8dd44932e91a6fa942c1b9976d0322302bfaf1d8c2f41b0bacc5f775cc94ce6

USER root

# jovyan owns $HOME and $CONDA_DIR (setgid "users" group, docker-stacks pattern);
# the uid is changed then ownership of the files already created with uid 1000 is taken back.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# The process stays 10001:100 (USER); the setgid of the directories now propagates group 0.
# linux-libc-dev (kernel headers, pulled by the base's libc6-dev): 7.0.0-42.42 -> 7.0.0-44.44 ->
# 7.0.0-48.48 (2026-12-09: 44.44 removed from the Ubuntu repository) -> 7.0.0-56.56 (2026-12-27, eight more
# CRITICAL CVEs were reported in 48) (resolute-updates; 7.0.0-43.43, pinned on 2026-11-11 for CVE-2026-90162, -98432,
# -98725 and -98805, is no longer served by the repository). Version CHECKED: outright failure if the
# repository moves on (then repin to the current version, `apt-cache policy` at the FROM digest).
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade linux-libc-dev=7.0.0-56.56 \
    && test "$(dpkg-query -W -f='${Version}' linux-libc-dev)" = "7.0.0-56.56" \
    && rm -rf /var/lib/apt/lists/*
# PyTables removed (2026-12-05): CVE-2026-134019 (CRITICAL, code execution on opening a booby-trapped
# HDF5 file: attributes unpickled automatically), 3.11.1 and earlier, with no fixed version. Nothing in
# the image depends on it (`pip show tables`: empty Required-by); only effect: `pandas.read_hdf`/`HDFStore`
# unavailable. `--force` removes ONLY this package. Put it back when a fixed version comes out.
RUN conda remove -y --force pytables \
    && conda clean -afy \
    && ! python -c 'import tables' 2>/dev/null \
    && ! ls /opt/conda/lib/python3*/site-packages/ | grep -q '^tables'
RUN usermod -u 10001 jovyan \
    && chown -R 10001:0 /home/jovyan /opt/conda \
    && chmod -R g=u /home/jovyan /opt/conda \
    && test -x /usr/bin/tini \
    && test "$(dpkg-query -W -f='${Version}' tini)" = "0.19.0-6" \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "8.18.0-1ubuntu2.8"

USER 10001:100
ENV NB_UID=10001 NB_USER=jovyan HOME=/home/jovyan

# Additions: mlflow, trino, boto3, duckdb, pyiceberg. Lock of ONLY the packages absent from the base (53),
# resolved against base-installed.txt (two packages of the base replaced: python-dateutil and pyarrow, see
# requirements.in); each wheel checked by its sha256, wheels only, --no-deps; `pip check` on the whole
# (one expected line: orjson is left out, CVE-2026-120506, see requirements.in).
# pyiceberg (lot 0 of the catalog, 2026-10-19; notebook jobs): same fix of the remote signature as
# the python, spark-py, dask and ray images (patch_pyiceberg_signer.py), proven at build by
# test_signer_race.py; the build fails if pyiceberg changes version.
COPY --chown=10001:100 requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY --chown=10001:100 patch_pyiceberg_signer.py test_signer_race.py /tmp/
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: \
        -r /tmp/requirements.lock \
    && { pip check > /tmp/pip-check || true; } && cat /tmp/pip-check \
    && [ "$(cat /tmp/pip-check)" = "trino 0.340.0 requires orjson, which is not installed." ] \
    && ! python3 -c 'import orjson' 2>/dev/null \
    && python3 -c 'import trino.client as c; assert c.json.__name__ == "json"' \
    && rm /tmp/pip-check \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/requirements.lock /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "start.sh"]
CMD ["start-notebook.py"]
