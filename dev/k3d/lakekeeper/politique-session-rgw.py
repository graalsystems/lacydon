#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Critère 3 de l'ADR 0084 : les identifiants VENDUS par Lakekeeper tiennent-ils sur le RGW ?

    uv run --with boto3 dev/k3d/lakekeeper/politique-session-rgw.py \
        --endpoint http://127.0.0.1:7480 --role-arn arn:aws:iam:::role/graal-iceberg-tenant \
        --bucket graal-iceberg [--poser-politique-bucket] [--taille-mo 100] [--garder]

Les clés du compte de l'ENTREPÔT (celui qu'AssumeRole fait endosser) viennent de l'environnement :
POC_S3_ACCESS_KEY / POC_S3_SECRET_KEY. Jamais en argument : elles finiraient dans l'historique.

┌─ POURQUOI CE SCRIPT EXISTE, ET POURQUOI IL NE PASSE PAS PAR LAKEKEEPER ──────────────────────────┐
│ Lakekeeper vend des identifiants STS dont la politique de SESSION ne vise que l'emplacement de   │
│ la table : `arn:aws:s3:::<bucket>/<clé de la table>/*` (+ ListBucket conditionné au préfixe, +   │
│ GetBucketLocation). Code lu : lakekeeper v0.14.1, crates/lakekeeper/src/service/storage/s3.rs,  │
│ `get_sts_policy_string` et `permission_to_actions`. Or graal a MESURÉ sur RGW 19.2 (ADR 0029 §5) │
│ que le RGW évalue `CreateMultipartUpload` sur l'ARN du BUCKET : la politique de session de la     │
│ façade porte pour cette raison un `s3:PutObject` sur le bucket, que celle de Lakekeeper n'a pas.  │
│ C'est le risque n° 1 du POC. Le script reproduit la politique de Lakekeeper OCTET POUR OCTET     │
│ (même construction, même JSON compact) et l'éprouve sur le S3 visé : il isole la question du    │
│ stockage de tout le reste (Lakekeeper, OpenFGA, réseau du cluster).                            │
└────────────────────────────────────────────────────────────────────────────────────────────────┘

Tout ce qu'il écrit vit sous un préfixe JETABLE `t_poc_lk_<aléa>/` (et `t_poc_lk_<aléa>_autre/`), et
est supprimé à la fin sauf `--garder` : il peut tourner sur le RGW de dev sans toucher aux tables.
`--poser-politique-bucket` écrit la politique du bucket de graal-api (TenantS3Isolation#bucketPolicy)
— à NE PAS passer sur dev, où graal-api la pose déjà (elle serait réécrite à l'identique, mais un
script n'a pas à toucher la configuration d'un bucket partagé).

Sortie : un tableau attendu / obtenu, code de sortie 0 si tout est conforme, 1 sinon.
"""
from __future__ import annotations

import argparse
import json
import os
import secrets
import sys
import tempfile

import boto3
from botocore.config import Config
from boto3.exceptions import S3UploadFailedError
from botocore.exceptions import ClientError


def lakekeeper_session_policy(bucket: str, table_key: str, permission: str) -> str:
    """`get_sts_policy_string` de lakekeeper v0.14.1, flavor s3-compat (partition `aws`)."""
    actions = {
        "read": ["s3:GetObject", "s3:GetObjectVersion"],
        "read-write": ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject",
                       "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"],
        "read-write-delete": ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject", "s3:DeleteObject",
                              "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"],
    }[permission]
    bucket_arn = f"arn:aws:s3:::{bucket.rstrip('/')}"
    key = (table_key.strip("/") + "/").replace("$", "${$}").replace("*", "${*}").replace("?", "${?}")
    key_wildcard = key + "*"
    policy = {
        "Version": "2012-10-17",
        "Statement": [
            {"Sid": "TableAccess", "Effect": "Allow", "Action": actions, "Resource": f"{bucket_arn}/{key_wildcard}"},
            {"Sid": "ListBucketForFolder", "Effect": "Allow", "Action": "s3:ListBucket", "Resource": bucket_arn,
             "Condition": {"StringLike": {"s3:prefix": key_wildcard}}},
            {"Sid": "GetBucketLocation", "Effect": "Allow", "Action": "s3:GetBucketLocation", "Resource": bucket_arn},
        ],
    }
    return json.dumps(policy, separators=(",", ":"))


def graal_bucket_policy(bucket: str) -> str:
    """TenantS3Isolation#bucketPolicy (graal-api) : copies, ACL non privées, grants et ACL d'objet refusés."""
    objects = f"arn:aws:s3:::{bucket}/*"

    def deny(sid, action, condition=None):
        d = {"Sid": sid, "Effect": "Deny", "Principal": "*", "Action": action, "Resource": objects}
        if condition:
            d["Condition"] = condition
        return d

    st = [deny("GraalDenyCopy", "s3:PutObject", {"StringLike": {"s3:x-amz-copy-source": "*"}}),
          deny("GraalDenyCannedAcl", "s3:PutObject", {"StringLike": {"s3:x-amz-acl": [
              "public-*", "authenticated-read", "aws-exec-read", "bucket-owner-*", "log-delivery-write"]}})]
    for g in ["read", "write", "read-acp", "write-acp", "full-control"]:
        st.append(deny("GraalDenyGrant" + g.replace("-", ""), "s3:PutObject", {"StringLike": {f"s3:x-amz-grant-{g}": "*"}}))
    st.append(deny("GraalDenyObjectAcl", ["s3:PutObjectAcl", "s3:PutObjectVersionAcl"]))
    return json.dumps({"Version": "2012-10-17", "Statement": st})


def code(fn) -> str:
    try:
        fn()
        return "OK"
    except ClientError as e:
        status = e.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
        return f"{status} {e.response.get('Error', {}).get('Code', '?')}"
    except S3UploadFailedError as e:
        # upload_file enveloppe l'erreur de CreateMultipartUpload / UploadPart : on garde son code.
        cause = e.__cause__ if isinstance(e.__cause__, ClientError) else None
        if cause is not None:
            status = cause.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
            return f"{status} {cause.response.get('Error', {}).get('Code', '?')}"
        return "ÉCHEC " + str(e).split(":")[-1].strip()[:60]
    except AssertionError:
        return "ÉCHEC valeur inattendue"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--endpoint", required=True)
    ap.add_argument("--role-arn", required=True)
    ap.add_argument("--bucket", default="graal-iceberg")
    ap.add_argument("--region", default="us-east-1")
    ap.add_argument("--taille-mo", type=int, default=100)
    ap.add_argument("--duree", type=int, default=900, help="sts-token-validity-seconds (ADR 0084 : 900)")
    ap.add_argument("--poser-politique-bucket", action="store_true")
    ap.add_argument("--creer-bucket", action="store_true")
    ap.add_argument("--garder", action="store_true")
    args = ap.parse_args()

    ak, sk = os.environ.get("POC_S3_ACCESS_KEY"), os.environ.get("POC_S3_SECRET_KEY")
    if not ak or not sk:
        print("POC_S3_ACCESS_KEY / POC_S3_SECRET_KEY absentes (le compte de l'entrepôt)", file=sys.stderr)
        return 2

    cfg = Config(s3={"addressing_style": "path"}, signature_version="s3v4",
                 request_checksum_calculation="when_required", response_checksum_validation="when_required",
                 retries={"max_attempts": 1})
    warehouse = boto3.client("s3", endpoint_url=args.endpoint, region_name=args.region,
                             aws_access_key_id=ak, aws_secret_access_key=sk, config=cfg)
    sts = boto3.client("sts", endpoint_url=args.endpoint, region_name=args.region,
                       aws_access_key_id=ak, aws_secret_access_key=sk, config=cfg)

    b = args.bucket
    if args.creer_bucket:
        code(lambda: warehouse.create_bucket(Bucket=b))
    if args.poser_politique_bucket:
        warehouse.put_bucket_policy(Bucket=b, Policy=graal_bucket_policy(b))

    alea = secrets.token_hex(4)
    tenant = f"t_poc_lk_{alea}"
    other_tenant = f"t_poc_lk_{alea}_autre"
    table = f"{tenant}/ventes-0193a2b4"          # emplacement d'une table, comme Lakekeeper le range
    other_table = f"{tenant}/stocks-0193a2b5"    # une autre table du MÊME locataire
    secret_key = f"{other_tenant}/secrets-0193a2b6/data/secret.parquet"
    warehouse.put_object(Bucket=b, Key=f"{other_table}/data/x.parquet", Body=b"autre table")
    warehouse.put_object(Bucket=b, Key=secret_key, Body=b"DONNEES DU LOCATAIRE B")

    results: list[tuple[str, str, str]] = []

    def check(label: str, expected: str, fn):
        got = code(fn)
        ok = (got == "OK") if expected == "OK" else got.startswith(expected)
        results.append((label, expected, got + ("" if ok else "   <-- ÉCART")))

    creds = {}
    for perm in ["read", "read-write-delete"]:
        policy = lakekeeper_session_policy(b, table, perm)
        r = sts.assume_role(RoleArn=args.role_arn, RoleSessionName="lakekeeper-sts",
                            DurationSeconds=args.duree, Policy=policy)
        creds[perm] = boto3.client("s3", endpoint_url=args.endpoint, region_name=args.region, config=cfg,
                                   aws_access_key_id=r["Credentials"]["AccessKeyId"],
                                   aws_secret_access_key=r["Credentials"]["SecretAccessKey"],
                                   aws_session_token=r["Credentials"]["SessionToken"])
    results.append(("AssumeRole (lecture, puis lecture+écriture)", "OK", "OK"))
    rw, ro = creds["read-write-delete"], creds["read"]

    check("écriture simple dans la table", "OK",
          lambda: rw.put_object(Bucket=b, Key=f"{table}/metadata/00000.metadata.json", Body=b"{}"))
    check("lecture dans la table", "OK", lambda: rw.get_object(Bucket=b, Key=f"{table}/metadata/00000.metadata.json")["Body"].read())
    check("liste du préfixe de la table", "OK", lambda: rw.list_objects_v2(Bucket=b, Prefix=f"{table}/"))

    with tempfile.NamedTemporaryFile() as f:
        f.write(os.urandom(1024 * 1024) * args.taille_mo)
        f.flush()
        from boto3.s3.transfer import TransferConfig
        tc = TransferConfig(multipart_threshold=8 * 1024 * 1024, multipart_chunksize=8 * 1024 * 1024, max_concurrency=4)
        check(f"ENVOI MULTIPART de {args.taille_mo} Mo dans la table (risque n° 1)", "OK",
              lambda: rw.upload_file(f.name, b, f"{table}/data/gros.parquet", Config=tc))
    check("taille relue de l'objet multipart", "OK",
          lambda: (_ for _ in ()).throw(AssertionError()) if rw.head_object(Bucket=b, Key=f"{table}/data/gros.parquet")["ContentLength"] != args.taille_mo * 1024 * 1024 else None)

    check("lecture seule : écriture refusée", "403", lambda: ro.put_object(Bucket=b, Key=f"{table}/data/y.parquet", Body=b"x"))
    check("lecture seule : multipart refusé", "403",
          lambda: ro.create_multipart_upload(Bucket=b, Key=f"{table}/data/z.parquet"))
    check("lecture d'une AUTRE table du locataire", "403", lambda: rw.get_object(Bucket=b, Key=f"{other_table}/data/x.parquet"))
    check("écriture dans une AUTRE table", "403", lambda: rw.put_object(Bucket=b, Key=f"{other_table}/data/w.parquet", Body=b"x"))
    check("lecture chez un AUTRE locataire", "403", lambda: rw.get_object(Bucket=b, Key=secret_key))
    check("liste hors du préfixe de la table", "403", lambda: rw.list_objects_v2(Bucket=b, Prefix=f"{other_tenant}/"))
    check("multipart démarré HORS de la table", "403",
          lambda: rw.create_multipart_upload(Bucket=b, Key=f"{other_table}/data/mp.parquet"))
    check("copie depuis un autre locataire (x-amz-copy-source)", "403",
          lambda: rw.copy_object(Bucket=b, Key=f"{table}/data/vol.parquet", CopySource={"Bucket": b, "Key": secret_key}))
    check("ACL publique à l'écriture (x-amz-acl public-read)", "403",
          lambda: rw.put_object(Bucket=b, Key=f"{table}/data/public.parquet", Body=b"x", ACL="public-read"))
    check("ACL publique posée après coup (PutObjectAcl)", "403",
          lambda: rw.put_object_acl(Bucket=b, Key=f"{table}/metadata/00000.metadata.json", ACL="public-read"))
    check("grant à tous (x-amz-grant-read)", "403",
          lambda: rw.put_object(Bucket=b, Key=f"{table}/data/grant.parquet", Body=b"x",
                                GrantRead='uri="http://acs.amazonaws.com/groups/global/AllUsers"'))
    check("suppression dans la table", "OK", lambda: rw.delete_object(Bucket=b, Key=f"{table}/metadata/00000.metadata.json"))

    width = max(len(r[0]) for r in results)
    print(f"S3 {args.endpoint}, bucket {b}, préfixe jetable {tenant}/ — politique de session de lakekeeper v0.14.1")
    for label, expected, got in results:
        print(f"  {label:<{width}}  attendu {expected:<4}  obtenu {got}")
    ecarts = [r for r in results if "ÉCART" in r[2]]

    if not args.garder:
        for prefix in (f"{tenant}/", f"{other_tenant}/"):
            for page in warehouse.get_paginator("list_objects_v2").paginate(Bucket=b, Prefix=prefix):
                for o in page.get("Contents", []):
                    warehouse.delete_object(Bucket=b, Key=o["Key"])
            for up in warehouse.list_multipart_uploads(Bucket=b, Prefix=prefix).get("Uploads", []):
                warehouse.abort_multipart_upload(Bucket=b, Key=up["Key"], UploadId=up["UploadId"])
    print(f"{len(results) - len(ecarts)}/{len(results)} conformes" + (f", {len(ecarts)} ÉCART(S)" if ecarts else ""))
    return 1 if ecarts else 0


if __name__ == "__main__":
    sys.exit(main())
