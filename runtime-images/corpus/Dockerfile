# SPDX-License-Identifier: Apache-2.0
# corpus: runtime of the large document corpus pipeline (pipelines/corpus), launched as a job of
# type `dlt` (ADR 0110): the code comes from a git repository cloned by the run's `git-clone` init container
# (the PLATFORM's dlt image; this image is that of the main container, the job's `docker_image`),
# then `python -m graal_corpus.<step>` with PYTHONPATH = the repository directory.
# What the image adds to the dlt image: MarkItDown (html/docx/pptx/xlsx/pdf conversion), pypdfium2
# (page rendering for OCR) and tesseract (OCR of scanned PDFs and images, French and English).
# Conventions: runtime-images/README.md. Smoke: smoke.sh.

# ── tesseract, compiled WITHOUT libarchive or libcurl ─────────────────────────────────────────────────
# The Debian package tesseract-ocr pulls libarchive13t64, hence libxml2 2.9.14: CVE-2026-6653 (CRITICAL),
# with no fixed version in Debian as of 2026-12-13, which the blocking scan refuses. tesseract only uses
# libarchive to read models from an archive, and libcurl to read an image by URL: the pipeline does
# neither. The training tools (pango, cairo, ICU) are not built either.
# OpenMP stays off (upstream default): one pod, several conversions in parallel.
# Four parallel compilations, not `nproc`: on a CI node it returns the node's cores, not the pod's limit.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f AS tesseract
ARG TESSERACT_VERSION=5.5.5
ARG TESSERACT_SHA256=b02cf6f37cfc95be5bf7e4b2d39e51997b1ac41f7beb4e2bd16777bb67561c79
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates curl cmake g++ make pkg-config libleptonica-dev libtiff-dev \
    && rm -rf /var/lib/apt/lists/*
RUN set -eu; \
    mkdir -p /src; \
    curl -fsSL --retry 3 -o /src/tesseract.tgz \
      "https://github.com/tesseract-ocr/tesseract/archive/refs/tags/${TESSERACT_VERSION}.tar.gz"; \
    echo "${TESSERACT_SHA256}  /src/tesseract.tgz" | sha256sum -c -; \
    tar -xzf /src/tesseract.tgz -C /src --strip-components=1; \
    cmake -S /src -B /src/build -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/opt/tesseract \
      -DBUILD_SHARED_LIBS=OFF -DBUILD_TRAINING_TOOLS=OFF -DGRAPHICS_DISABLED=ON -DENABLE_NATIVE=OFF \
      -DDISABLE_ARCHIVE=ON -DDISABLE_CURL=ON; \
    cmake --build /src/build --parallel 4; \
    cmake --install /src/build --strip

FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3); git: clone of the repository by the init container;
# libleptonica6 and libtiff6: libraries of the tesseract compiled above; tesseract-ocr-{fra,eng,osd}: its
# models, without a dependency on the program (fallback OCR: without it, scans are rejected as `needs_ocr`).
# Debian 13 packages pinned as of 2026-12-12 (trixie and trixie-security).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        git=1:2.47.3-0+deb13u1 \
        ca-certificates=20250419+deb13u1 \
        libleptonica6=1.84.1-4 \
        libtiff6=4.7.0-3+deb13u3 \
        tesseract-ocr-eng=1:4.1.0-2 \
        tesseract-ocr-fra=1:4.1.0-2 \
        tesseract-ocr-osd=1:4.1.0-2 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=tesseract /opt/tesseract/bin/tesseract /usr/local/bin/tesseract
# Build guard: no missing library, and neither libarchive, libxml2 nor libcurl loaded by tesseract.
RUN set -eu; \
    libs="$(ldd /usr/local/bin/tesseract)"; \
    if echo "$libs" | grep -E 'not found|libarchive|libxml2|libcurl'; then exit 1; fi; \
    TESSDATA_PREFIX=/usr/share/tesseract-ocr/5/tessdata tesseract --list-langs

# Complete lock file, sha256 verified, wheels only.
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI passes the platform cache; elsewhere, PyPI (see runtime-images/dbt).
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# Read-only rootfs: dlt's local state (pipelines, load files) goes under /tmp.
# RUNTIME__DLTHUB_TELEMETRY=false: no outbound telemetry (the pod only has egress to its
# connections). GIT_TERMINAL_PROMPT=0: a clone without credentials fails instead of waiting.
# OMP/OPENBLAS/MKL_NUM_THREADS=1: few native threads at the time of the `fork` of the isolated conversions.
# OMP_THREAD_LIMIT=1: single-threaded tesseract (one pod, several conversions in parallel).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DLT_DATA_DIR=/tmp/graal-dlt \
    RUNTIME__DLTHUB_TELEMETRY=false \
    GIT_TERMINAL_PROMPT=0 \
    OMP_NUM_THREADS=1 \
    OPENBLAS_NUM_THREADS=1 \
    MKL_NUM_THREADS=1 \
    OMP_THREAD_LIMIT=1 \
    TESSDATA_PREFIX=/usr/share/tesseract-ocr/5/tessdata
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python", "-c", "import dlt, markitdown, pypdfium2; print(dlt.__version__)"]
