#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Recopie un bucket S3 CLÉ POUR CLÉ d'un stockage vers un autre (POC de l'ADR 0084, poc-k3d.sh).

    uv run --with boto3 python -I dev/k3d/lakekeeper/miroir-bucket.py --source URL --source-key AK \
        --source-secret SK --cible URL --bucket graal-iceberg      # clés de la cible : POC_S3_* de l'env

Les tables Iceberg de la pile A vivent dans le SeaweedFS de dev/compose.yaml ; leurs `metadata_location`
(s3://graal-iceberg/…) ne nomment pas l'endpoint. Recopiées aux MÊMES clés sur le RGW 20.2.4 du POC,
elles y sont lisibles telles quelles : c'est ce qui permet d'éprouver l'enregistrement sans copie
(`register`) sur le stockage du POC. Idempotent : un objet déjà présent à la même taille est sauté.
"""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

import boto3
from botocore.config import Config


def client(url: str, ak: str, sk: str):
    return boto3.client("s3", endpoint_url=url, region_name="us-east-1", aws_access_key_id=ak, aws_secret_access_key=sk,
                        config=Config(s3={"addressing_style": "path"}, request_checksum_calculation="when_required",
                                      response_checksum_validation="when_required"))


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--source", required=True)
    p.add_argument("--source-key", required=True)
    p.add_argument("--source-secret", required=True)
    p.add_argument("--cible", required=True)
    p.add_argument("--bucket", default="graal-iceberg")
    p.add_argument("--compte", help="fichier où écrire le nombre d'objets de la cible APRÈS le miroir (critère 5)")
    a = p.parse_args()
    cles = {}
    fichier = Path(__file__).resolve().parents[3] / "dev/data/rgw-poc/keys.env"
    for ligne in fichier.read_text().splitlines():
        if "=" in ligne:
            k, v = ligne.split("=", 1)
            cles[k] = v
    src = client(a.source, a.source_key, a.source_secret)
    dst = client(a.cible, os.environ.get("POC_S3_ACCESS_KEY", cles["POC_S3_ACCESS_KEY"]),
                 os.environ.get("POC_S3_SECRET_KEY", cles["POC_S3_SECRET_KEY"]))
    present = {}
    for page in dst.get_paginator("list_objects_v2").paginate(Bucket=a.bucket):
        for o in page.get("Contents", []):
            present[o["Key"]] = o["Size"]
    copies = sautes = 0
    for page in src.get_paginator("list_objects_v2").paginate(Bucket=a.bucket):
        for o in page.get("Contents", []):
            if present.get(o["Key"]) == o["Size"]:
                sautes += 1
                continue
            corps = src.get_object(Bucket=a.bucket, Key=o["Key"])["Body"].read()
            dst.put_object(Bucket=a.bucket, Key=o["Key"], Body=corps)
            copies += 1
    print(f"miroir {a.source}/{a.bucket} → {a.cible}/{a.bucket} : {copies} copié(s), {sautes} déjà présent(s)")
    if a.compte:
        n = sum(len(page.get("Contents", [])) for page in dst.get_paginator("list_objects_v2").paginate(Bucket=a.bucket))
        Path(a.compte).write_text(f"{n}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
