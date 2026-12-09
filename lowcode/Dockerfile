# SPDX-License-Identifier: Apache-2.0
# Moteur low-code de graal — image interne, non-root, rootfs en lecture seule.
#
# Cible : <registre de la plateforme>/graal/graal-lowcode:<tag>
#
# Bases ÉPINGLÉES PAR DIGEST (résolus le 2026-09-24). Un tag flottant rend le
# build non reproductible et laisse passer une base changée sous le pied.
#   python:3.13-slim                -> sha256:8d9d0b8b…
#   ghcr.io/astral-sh/uv:0.11.27    -> sha256:4d01caf3…
# Pour les rafraîchir : `crane digest python:3.13-slim`.

# ── uv (utilisé seulement pendant le build) ──────────────────────────────────
FROM ghcr.io/astral-sh/uv:0.11.27@sha256:4d01caf3b22dfd11003455e2e68153da08c4ee1fa54fdbd166c6282d22693419 AS uv

# ── étage de construction ────────────────────────────────────────────────────
FROM python:3.13-slim@sha256:8d9d0b8bcf6506481eae4907c18f5e3e7902e629f5f6d684f9e7c32e85e3ddf0 AS builder

COPY --from=uv /uv /usr/local/bin/uv

ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    UV_PROJECT_ENVIRONMENT=/opt/venv

WORKDIR /src

# Deux `uv sync` : le premier ne pose que les dépendances (couche mise en cache
# tant que le lock ne bouge pas), le second ajoute le paquet `etl`.
COPY pyproject.toml uv.lock README.md ./
# Index PyPI : la CI passe le cache de la plateforme (build-arg de kaniko-build), ailleurs l'upstream.
# `uv sync` l'ignorerait (il telecharge les URLs de uv.lock) : le lock est exporte (`--locked` garde le
# controle de derive) puis installe avec --require-hashes, l'index sert les fichiers mêmes du lock.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# Proxy d'entreprise qui intercepte TLS (pile compose de dev/, GRAAL_BUILD_CA_FILE) : son autorité
# arrive en SECRET de build `build_ca`, FACULTATIF. Présente, elle est AJOUTÉE au magasin du système
# (jamais substituée) dans un fichier de /tmp que lit uv (SSL_CERT_FILE), le temps de ces deux RUN ;
# l'image finale ne copie que /opt/venv. Absente — la CI, kaniko —, ces lignes ne font rien.
RUN --mount=type=cache,target=/root/.cache/uv \
    --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cat /etc/ssl/certs/ca-certificates.crt /run/secrets/build_ca > /tmp/graal-build-ca.pem \
      && export SSL_CERT_FILE=/tmp/graal-build-ca.pem; \
    fi \
 && uv export --locked --no-dev --no-emit-project --quiet -o /tmp/requirements.txt \
 && uv venv "$UV_PROJECT_ENVIRONMENT" \
 && uv pip install --python "$UV_PROJECT_ENVIRONMENT/bin/python" --require-hashes \
      --index-url "$PIP_INDEX_URL" -r /tmp/requirements.txt \
 && rm -f /tmp/requirements.txt /tmp/graal-build-ca.pem

COPY src ./src
RUN --mount=type=cache,target=/root/.cache/uv \
    --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cat /etc/ssl/certs/ca-certificates.crt /run/secrets/build_ca > /tmp/graal-build-ca.pem \
      && export SSL_CERT_FILE=/tmp/graal-build-ca.pem; \
    fi \
 && uv pip install --python "$UV_PROJECT_ENVIRONMENT/bin/python" --no-deps --index-url "$PIP_INDEX_URL" . \
 && rm -f /tmp/graal-build-ca.pem

# ── image finale ─────────────────────────────────────────────────────────────
FROM python:3.13-slim@sha256:8d9d0b8bcf6506481eae4907c18f5e3e7902e629f5f6d684f9e7c32e85e3ddf0

LABEL org.opencontainers.image.title="graal-lowcode" \
      org.opencontainers.image.description="Moteur low-code : un DAG en entrée, du code Pandas/PySpark/Dask/Flink/Beam/Java en sortie." \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon" \
      org.opencontainers.image.licenses="Apache-2.0"

# Le uid doit exister dans /etc/passwd : sinon `getpwuid` échoue et certaines
# bibliothèques (fsspec, azure-identity) partent en erreur en cherchant $HOME.
# pip du socle retiré (2026-10-22) : inutile au service (le venv vient de uv) et il vendore un
# certifi périmé (2026.6.17, GHSA-6q48-6c7w-9gw2) que le gate Trivy refuse.
RUN useradd --uid 10001 --gid 0 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin lowcode \
    && python -m pip uninstall --yes --root-user-action=ignore pip

ENV PATH="/opt/venv/bin:${PATH}" \
    PYTHONUNBUFFERED=1 \
    # Aucune écriture hors de /tmp : le rootfs est monté en lecture seule et le
    # bytecode est déjà compilé dans l'étage builder (UV_COMPILE_BYTECODE).
    PYTHONDONTWRITEBYTECODE=1 \
    HOME=/tmp \
    TMPDIR=/tmp \
    PORT=8000 \
    WORKERS=1

COPY --from=builder --chown=root:root /opt/venv /opt/venv

# uid numérique (et non un nom) : PodSecurity `restricted` exige de pouvoir
# constater `runAsNonRoot` sans résoudre le nom dans l'image.
USER 10001

WORKDIR /tmp

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD ["python", "-c", "import urllib.request,sys,os; sys.exit(0 if urllib.request.urlopen(f\"http://127.0.0.1:{os.environ.get('PORT','8000')}/health/readiness\").status == 200 else 1)"]

CMD ["python", "-m", "etl.run"]
