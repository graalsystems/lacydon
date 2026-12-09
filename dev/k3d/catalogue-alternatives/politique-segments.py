# SPDX-License-Identifier: Apache-2.0
"""La déclaration GraalDenyDotSegments de TenantS3Isolation#bucketPolicy (ADR 0087, mesure 7), posée sur un bucket de
TEST du RGW 20.2.4 du POC (jamais celui de l'entrepôt) : refuse-t-elle l'écriture, la lecture et la suppression d'une
clé à segment `..` ou `.`, et seulement elles ?

    dev/k3d/lakekeeper/rgw.sh && (. dev/data/rgw-poc/keys.env && AK=$POC_S3_ACCESS_KEY SK=$POC_S3_SECRET_KEY \\
      dev/data/catalogue-alternatives/venv/bin/python -I dev/k3d/catalogue-alternatives/politique-segments.py)
"""
import json, os, uuid

import boto3
from botocore.config import Config

S3 = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")
BUCKET = f"graal-segments-{uuid.uuid4().hex[:6]}"
s3 = boto3.client("s3", endpoint_url=S3, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
b = f"arn:aws:s3:::{BUCKET}/"
# La déclaration telle que TenantS3Isolation#bucketPolicy l'écrit (TenantS3IsolationTest la fige).
policy = {"Version": "2012-10-17", "Statement": [{"Sid": "GraalDenyDotSegments", "Effect": "Deny", "Principal": "*", "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
                                                  "Resource": [b + "*/../*", b + "../*", b + "*/./*", b + "./*"]}]}
# Des clés à segment écrites AVANT la politique (le RGW les garde littéralement) : sans objet existant, un GET
# rend NoSuchKey avant toute évaluation du refus, et la lecture ne serait pas prouvée.
EXISTANTES = ("t_a/../t_b/x", "../t_b/x", "t_a/./x")
s3.create_bucket(Bucket=BUCKET)
try:
    for key in EXISTANTES:
        s3.put_object(Bucket=BUCKET, Key=key, Body=b"x")
    print(f"• {len(EXISTANTES)} clés à segment écrites avant la politique")
    s3.put_bucket_policy(Bucket=BUCKET, Policy=json.dumps(policy))
    print(f"• politique posée sur le bucket de test {BUCKET}")
    for key, attendu in (("t_a/x.parquet", "accepté"), ("t_a/sous/y.parquet", "accepté"), ("t_a/../t_b/x", "refusé"),
                         ("../t_b/x", "refusé"), ("t_a/./x", "refusé"), ("./x", "refusé"), ("t_a/..x/y", "accepté"), ("t_a/a.b/y", "accepté")):
        try:
            s3.put_object(Bucket=BUCKET, Key=key, Body=b"x")
            obtenu = "accepté"
        except Exception as e:  # noqa: BLE001 — la sonde rend l'erreur telle quelle
            obtenu = "refusé" if getattr(e, "response", {}).get("Error", {}).get("Code") == "AccessDenied" else f"erreur {type(e).__name__}"
        print(f"• PUT « {key} » → {obtenu} ({'CONFORME' if obtenu == attendu else 'ÉCART'}, attendu {attendu})")
    # Lecture et suppression : une clé ordinaire reste lisible et effaçable ; une clé à segment EXISTANTE est
    # refusée (AccessDenied).
    for verbe, appel in (("GET", lambda k: s3.get_object(Bucket=BUCKET, Key=k)), ("DELETE", lambda k: s3.delete_object(Bucket=BUCKET, Key=k))):
        for key, attendu in (("t_a/x.parquet", "accepté"), ("t_a/../t_b/x", "refusé"), ("../t_b/x", "refusé"), ("t_a/./x", "refusé")):
            try:
                appel(key)
                obtenu = "accepté"
            except Exception as e:  # noqa: BLE001
                code = getattr(e, "response", {}).get("Error", {}).get("Code")
                obtenu = "refusé" if code == "AccessDenied" else f"erreur {code or type(e).__name__}"
            print(f"• {verbe} « {key} » → {obtenu} ({'CONFORME' if obtenu == attendu else 'ÉCART'}, attendu {attendu})")
        if verbe == "GET":
            continue
finally:
    # La politique d'abord : elle refuse la suppression des clés à segment.
    s3.delete_bucket_policy(Bucket=BUCKET)
    for o in s3.list_objects_v2(Bucket=BUCKET).get("Contents", []):
        s3.delete_object(Bucket=BUCKET, Key=o["Key"])
    s3.delete_bucket(Bucket=BUCKET)
    print(f"• bucket de test {BUCKET} supprimé")
