# SPDX-License-Identifier: Apache-2.0
"""SeaweedFS (S3) of the local loop, directly with boto3.

Data upload goes through DIRECT S3 and not through `POST /buckets/{id}/data`: the API can only
upload by multipart from the console, and 42 MiB of Parquet have no business in the
graal-api process. The bucket is then DECLARED to graal with `POST /buckets` (uri of type `s3`),
which is enough for the console to browse it (`GET /buckets/{id}/data`). See README.md.
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass

import boto3
from botocore.client import Config as BotoConfig
from botocore.exceptions import ClientError


@dataclass(frozen=True)
class S3Object:
    key_name: str
    size: int
    etag: str


def md5_hex(byte_count: bytes) -> str:
    return hashlib.md5(byte_count, usedforsecurity=False).hexdigest()


class Storage:
    def __init__(self, endpoint: str, access_key: str, secret_key: str) -> None:
        self.endpoint = endpoint
        self._s3 = boto3.client(
            "s3",
            endpoint_url=endpoint,
            aws_access_key_id=access_key,
            aws_secret_access_key=secret_key,
            region_name="us-east-1",
            config=BotoConfig(s3={"addressing_style": "path"}, retries={"max_attempts": 3}),
        )

    def bucket_exists(self, bucket: str) -> bool:
        try:
            self._s3.head_bucket(Bucket=bucket)
            return True
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") in ("404", "NoSuchBucket", "NotFound"):
                return False
            raise

    def make_bucket(self, bucket: str) -> None:
        self._s3.create_bucket(Bucket=bucket)

    def list_items(self, bucket: str, prefix_value: str = "") -> list[S3Object]:
        objects: list[S3Object] = []
        for page in self._s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix=prefix_value):
            for o in page.get("Contents", []):
                objects.append(S3Object(o["Key"], int(o["Size"]), str(o.get("ETag", "")).strip('"')))
        return objects

    def etag(self, bucket: str, key_name: str) -> str | None:
        try:
            return str(self._s3.head_object(Bucket=bucket, Key=key_name)["ETag"]).strip('"')
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") in ("404", "NoSuchKey", "NotFound"):
                return None
            raise

    def upload(self, bucket: str, key_name: str, byte_count: bytes) -> tuple[bool, str]:
        """(sent?, etag). Does not send if the object in place already has the same MD5 (ETag of a simple upload)."""
        digest = md5_hex(byte_count)
        if self.etag(bucket, key_name) == digest:
            return False, digest
        self._s3.put_object(Bucket=bucket, Key=key_name, Body=byte_count)
        return True, digest

    def delete_prefix(self, bucket: str, prefix_value: str) -> int:
        keys = [o.key_name for o in self.list_items(bucket, prefix_value)]
        for i in range(0, len(keys), 1000):
            lot = keys[i : i + 1000]
            self._s3.delete_objects(Bucket=bucket, Delete={"Objects": [{"Key": k} for k in lot], "Quiet": True})
        return len(keys)

    def remove_bucket(self, bucket: str) -> None:
        self._s3.delete_bucket(Bucket=bucket)
