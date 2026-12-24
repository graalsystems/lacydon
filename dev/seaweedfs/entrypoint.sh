#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Renders the static S3 identities config (s3.json.tmpl) from S3_ACCESS_KEY / S3_SECRET_KEY,
# then delegates to the image's original entrypoint (which drops privileges to the seaweed user).
# One declared identity => anonymous requests are refused (verified by dev/smoke/smoke.sh).
set -eu

: "${S3_ACCESS_KEY:?S3_ACCESS_KEY missing}"
: "${S3_SECRET_KEY:?S3_SECRET_KEY missing}"

escape() { printf '%s' "$1" | sed -e 's/[\\&|]/\\&/g'; }

sed -e "s|\${S3_ACCESS_KEY}|$(escape "$S3_ACCESS_KEY")|g" \
    -e "s|\${S3_SECRET_KEY}|$(escape "$S3_SECRET_KEY")|g" \
    /graal/s3.json.tmpl > /tmp/graal-s3.json
chmod 0644 /tmp/graal-s3.json

exec /entrypoint.sh "$@"
