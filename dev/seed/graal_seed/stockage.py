# SPDX-License-Identifier: Apache-2.0
"""SeaweedFS (S3) de la boucle locale, en direct par boto3.

Le dépôt des données passe par S3 DIRECT et non par `POST /buckets/{id}/data` : l'API ne sait
téléverser que par multipart depuis la console, et 42 Mio de Parquet n'ont rien à faire dans le
processus graal-api. Le bucket est ensuite DÉCLARÉ à graal par `POST /buckets` (uri de type `s3`),
ce qui suffit à la console pour le parcourir (`GET /buckets/{id}/data`). Voir README.md.
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass

import boto3
from botocore.client import Config as BotoConfig
from botocore.exceptions import ClientError


@dataclass(frozen=True)
class Objet:
    cle: str
    taille: int
    etag: str


def md5_hex(octets: bytes) -> str:
    return hashlib.md5(octets, usedforsecurity=False).hexdigest()


class Stockage:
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

    def bucket_existe(self, bucket: str) -> bool:
        try:
            self._s3.head_bucket(Bucket=bucket)
            return True
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") in ("404", "NoSuchBucket", "NotFound"):
                return False
            raise

    def creer_bucket(self, bucket: str) -> None:
        self._s3.create_bucket(Bucket=bucket)

    def lister(self, bucket: str, prefixe: str = "") -> list[Objet]:
        objets: list[Objet] = []
        for page in self._s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix=prefixe):
            for o in page.get("Contents", []):
                objets.append(Objet(o["Key"], int(o["Size"]), str(o.get("ETag", "")).strip('"')))
        return objets

    def etag(self, bucket: str, cle: str) -> str | None:
        try:
            return str(self._s3.head_object(Bucket=bucket, Key=cle)["ETag"]).strip('"')
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") in ("404", "NoSuchKey", "NotFound"):
                return None
            raise

    def deposer(self, bucket: str, cle: str, octets: bytes) -> tuple[bool, str]:
        """(envoyé ?, etag). N'envoie pas si l'objet en place a déjà le même MD5 (ETag d'un envoi simple)."""
        empreinte = md5_hex(octets)
        if self.etag(bucket, cle) == empreinte:
            return False, empreinte
        self._s3.put_object(Bucket=bucket, Key=cle, Body=octets)
        return True, empreinte

    def supprimer_prefixe(self, bucket: str, prefixe: str) -> int:
        cles = [o.cle for o in self.lister(bucket, prefixe)]
        for i in range(0, len(cles), 1000):
            lot = cles[i : i + 1000]
            self._s3.delete_objects(Bucket=bucket, Delete={"Objects": [{"Key": k} for k in lot], "Quiet": True})
        return len(cles)

    def supprimer_bucket(self, bucket: str) -> None:
        self._s3.delete_bucket(Bucket=bucket)
