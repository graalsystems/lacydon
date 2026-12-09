#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Démarre RStudio Server en mono-utilisateur non-root (orchestrateur-runs.md §4.2).
# rserver tourne sous l'uid courant (10001) ; sans root il ne peut pas changer d'identité,
# donc --server-user doit être l'utilisateur courant et la session R tourne sous le même
# uid. Aucune écriture hors de /tmp et HOME.
#
# Jamais --auth-none (ADR 0028) : la connexion exige l'identifiant dérivé que graal-api pose
# dans GRAAL_TOOL_CREDENTIAL, vérifié par graal-auth-helper. Sans lui, rserver ne démarre pas.
set -euo pipefail

credential="${GRAAL_TOOL_CREDENTIAL:-}"
if [[ ${#credential} -lt 32 ]]; then
  echo "graal-rstudio-start : GRAAL_TOOL_CREDENTIAL absent ou trop court, refus de démarrer sans authentification" >&2
  exit 64
fi
for arg in "$@"; do
  if [[ "$arg" == --auth-* ]]; then
    echo "graal-rstudio-start : option d'authentification refusée ($arg)" >&2
    exit 64
  fi
done

run=/tmp/rstudio-server
mkdir -p "$run/db"
# L'identifiant passe dans un fichier lisible du seul uid, puis sort de l'environnement : la session
# R (Sys.getenv, Terminal) ne l'hérite pas par mégarde. graal-auth-helper lit ce fichier.
(umask 077; printf '%s' "$credential" > "$run/credential")
unset GRAAL_TOOL_CREDENTIAL credential
if [[ ! -s "$run/secure-cookie-key" ]]; then
  # Clé de signature des cookies, propre au pod, jamais imprimée.
  (umask 077; od -An -N32 -tx1 /dev/urandom | tr -d ' \n' > "$run/secure-cookie-key")
fi

exec /usr/lib/rstudio-server/bin/rserver \
  --server-daemonize=0 \
  --auth-none=0 \
  --auth-pam-helper-path=/usr/local/bin/graal-auth-helper \
  --auth-encrypt-password=0 \
  --auth-sign-in-throttle-seconds=0 \
  --auth-cookies-force-secure="${RSTUDIO_SECURE_COOKIES:-0}" \
  --server-user="$(id -un)" \
  --www-address="${RSTUDIO_WWW_ADDRESS:-127.0.0.1}" \
  --www-port="${RSTUDIO_WWW_PORT:-8787}" \
  --server-data-dir="$run" \
  --server-pid-file="$run/rserver.pid" \
  --secure-cookie-key-file="$run/secure-cookie-key" \
  --database-config-file=/etc/rstudio/database.conf \
  "$@"
