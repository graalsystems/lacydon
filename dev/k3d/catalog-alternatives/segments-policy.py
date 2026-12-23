# SPDX-License-Identifier: Apache-2.0
"""The GraalDenyDotSegments declaration of TenantS3Isolation#bucketPolicy (ADR 0087, measurement 7), set on a
TEST bucket of the POC's RGW 20.2.4 (never that of the warehouse): does it refuse writing, reading and deleting a
key with a `..` or `.` segment, and only those?

    dev/k3d/lakekeeper/rgw.sh && (. dev/data/rgw-poc/keys.env && AK=$POC_S3_ACCESS_KEY SK=$POC_S3_SECRET_KEY \\
      dev/data/catalog-alternatives/venv/bin/python -I dev/k3d/catalog-alternatives/segments-policy.py)
"""
import json, os, uuid

import boto3
from botocore.config import Config

S3 = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")
BUCKET = f"graal-segments-{uuid.uuid4().hex[:6]}"
s3 = boto3.client("s3", endpoint_url=S3, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
b = f"arn:aws:s3:::{BUCKET}/"
# The declaration as TenantS3Isolation#bucketPolicy writes it (TenantS3IsolationTest pins it).
policy = {"Version": "2012-10-17", "Statement": [{"Sid": "GraalDenyDotSegments", "Effect": "Deny", "Principal": "*", "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
                                                  "Resource": [b + "*/../*", b + "../*", b + "*/./*", b + "./*"]}]}
# Keys with a segment written BEFORE the policy (the RGW keeps them literally): without an existing object, a GET
# returns NoSuchKey before any evaluation of the deny, and the read would not be proven.
EXISTING = ("t_a/../t_b/x", "../t_b/x", "t_a/./x")
s3.create_bucket(Bucket=BUCKET)
try:
    for key in EXISTING:
        s3.put_object(Bucket=BUCKET, Key=key, Body=b"x")
    print(f"• {len(EXISTING)} keys with segments written before the policy")
    s3.put_bucket_policy(Bucket=BUCKET, Policy=json.dumps(policy))
    print(f"• policy set on the test bucket {BUCKET}")
    for key, expected_value in (("t_a/x.parquet", "accepted"), ("t_a/sub/y.parquet", "accepted"), ("t_a/../t_b/x", "refused"),
                         ("../t_b/x", "refused"), ("t_a/./x", "refused"), ("./x", "refused"), ("t_a/..x/y", "accepted"), ("t_a/a.b/y", "accepted")):
        try:
            s3.put_object(Bucket=BUCKET, Key=key, Body=b"x")
            actual = "accepted"
        except Exception as e:  # noqa: BLE001 — the probe returns the error as is
            actual = "refused" if getattr(e, "response", {}).get("Error", {}).get("Code") == "AccessDenied" else f"error {type(e).__name__}"
        print(f"• PUT '{key}' → {actual} ({'COMPLIANT' if actual == expected_value else 'MISMATCH'}, expected {expected_value})")
    # Read and delete: an ordinary key stays readable and erasable; an EXISTING key with a segment is
    # refused (AccessDenied).
    for verb, call in (("GET", lambda k: s3.get_object(Bucket=BUCKET, Key=k)), ("DELETE", lambda k: s3.delete_object(Bucket=BUCKET, Key=k))):
        for key, expected_value in (("t_a/x.parquet", "accepted"), ("t_a/../t_b/x", "refused"), ("../t_b/x", "refused"), ("t_a/./x", "refused")):
            try:
                call(key)
                actual = "accepted"
            except Exception as e:  # noqa: BLE001
                code = getattr(e, "response", {}).get("Error", {}).get("Code")
                actual = "refused" if code == "AccessDenied" else f"error {code or type(e).__name__}"
            print(f"• {verb} '{key}' → {actual} ({'COMPLIANT' if actual == expected_value else 'MISMATCH'}, expected {expected_value})")
        if verb == "GET":
            continue
finally:
    # The policy first: it refuses deleting keys with a segment.
    s3.delete_bucket_policy(Bucket=BUCKET)
    for o in s3.list_objects_v2(Bucket=BUCKET).get("Contents", []):
        s3.delete_object(Bucket=BUCKET, Key=o["Key"])
    s3.delete_bucket(Bucket=BUCKET)
    print(f"• test bucket {BUCKET} deleted")
