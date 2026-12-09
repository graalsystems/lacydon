#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Rend la config d'identités S3 statique (s3.json.tmpl) à partir de S3_ACCESS_KEY / S3_SECRET_KEY,
# puis délègue à l'entrypoint d'origine de l'image (qui abaisse les privilèges vers l'utilisateur seaweed).
# Une identité déclarée => les requêtes anonymes sont refusées (vérifié par dev/smoke/smoke.sh).
set -eu

: "${S3_ACCESS_KEY:?S3_ACCESS_KEY manquant}"
: "${S3_SECRET_KEY:?S3_SECRET_KEY manquant}"

escape() { printf '%s' "$1" | sed -e 's/[\\&|]/\\&/g'; }

sed -e "s|\${S3_ACCESS_KEY}|$(escape "$S3_ACCESS_KEY")|g" \
    -e "s|\${S3_SECRET_KEY}|$(escape "$S3_SECRET_KEY")|g" \
    /graal/s3.json.tmpl > /tmp/graal-s3.json
chmod 0644 /tmp/graal-s3.json

exec /entrypoint.sh "$@"
