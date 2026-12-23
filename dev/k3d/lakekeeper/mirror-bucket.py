#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Copies an S3 bucket KEY FOR KEY from one storage to another (POC of ADR 0084, poc-k3d.sh).

    uv run --with boto3 python -I dev/k3d/lakekeeper/mirror-bucket.py --source URL --source-key AK \
        --source-secret SK --target URL --bucket graal-iceberg      # target keys: POC_S3_* from the env

The Iceberg tables of stack A live in the SeaweedFS of dev/compose.yaml; their `metadata_location`
(s3://graal-iceberg/…) does not name the endpoint. Copied to the SAME keys on the POC's RGW 20.2.4,
they are readable there as is: this is what makes it possible to test registration without copy
(`register`) on the POC storage. Idempotent: an object already present with the same size is skipped.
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
    p.add_argument("--target", required=True)
    p.add_argument("--bucket", default="graal-iceberg")
    p.add_argument("--count-file", help="file where to write the number of objects in the target AFTER the mirror (criterion 5)")
    a = p.parse_args()
    keys = {}
    file_path = Path(__file__).resolve().parents[3] / "dev/data/rgw-poc/keys.env"
    for line in file_path.read_text().splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            keys[k] = v
    src = client(a.source, a.source_key, a.source_secret)
    dst = client(a.target, os.environ.get("POC_S3_ACCESS_KEY", keys["POC_S3_ACCESS_KEY"]),
                 os.environ.get("POC_S3_SECRET_KEY", keys["POC_S3_SECRET_KEY"]))
    present = {}
    for page in dst.get_paginator("list_objects_v2").paginate(Bucket=a.bucket):
        for o in page.get("Contents", []):
            present[o["Key"]] = o["Size"]
    copies = skipped = 0
    for page in src.get_paginator("list_objects_v2").paginate(Bucket=a.bucket):
        for o in page.get("Contents", []):
            if present.get(o["Key"]) == o["Size"]:
                skipped += 1
                continue
            body = src.get_object(Bucket=a.bucket, Key=o["Key"])["Body"].read()
            dst.put_object(Bucket=a.bucket, Key=o["Key"], Body=body)
            copies += 1
    print(f"mirror {a.source}/{a.bucket} → {a.target}/{a.bucket}: {copies} copied, {skipped} already present")
    if a.count_file:
        n = sum(len(page.get("Contents", [])) for page in dst.get_paginator("list_objects_v2").paginate(Bucket=a.bucket))
        Path(a.count_file).write_text(f"{n}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
