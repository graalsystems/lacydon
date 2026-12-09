# SPDX-License-Identifier: Apache-2.0
"""Course de la signature distante de pyiceberg 0.12.0 (relevée sur dev le 2026-10-05).

`pyiceberg.io.fsspec._s3` fait, à CHAQUE appel, `unregister` puis `register_last` du signataire sur
le client S3 — et ce client est PARTAGÉ entre threads (cache d'instances de fsspec). Une requête émise
par un autre thread entre les deux part sans signature : RGW la voit `anonymous` et répond 403
(un second append Iceberg sur deux échouait). Ce test émet `before-sign.s3` en boucle pendant qu'un
autre thread rappelle `_s3` : chaque émission doit trouver le signataire. Rouge sans le correctif.
"""
import asyncio
import threading

import pyiceberg.io.fsspec as m
from botocore import UNSIGNED
from botocore.awsrequest import AWSRequest
from pyiceberg.io import S3_ENDPOINT, S3_REGION, S3_SIGNER

appels = {"n": 0}


class Compteur(m.S3RequestSigner):
    def __call__(self, request, **_):
        appels["n"] += 1


m.SIGNERS["GraalCompteur"] = Compteur
props = {S3_SIGNER: "GraalCompteur", S3_ENDPOINT: "http://127.0.0.1:1", S3_REGION: "us-east-1"}
fs = m._s3(props)
stop = threading.Event()


def rebinder():
    while not stop.is_set():
        m._s3(props)


t = threading.Thread(target=rebinder)
t.start()
emissions = 50_000


async def emettre():
    # L'émetteur d'aiobotocore est asynchrone : chaque émission est attendue, comme dans un envoi réel.
    for _ in range(emissions):
        requete = AWSRequest(method="PUT", url="http://127.0.0.1:1/b/t_x/k")
        requete.auth_path = "/b/t_x/k"
        requete.context = {}
        await fs.s3.meta.events.emit("before-sign.s3.PutObject", request=requete, signature_version=UNSIGNED,
                                      region_name="us-east-1", signing_name="s3", operation_name="PutObject",
                                      request_signer=None)
        await asyncio.sleep(0)


try:
    asyncio.run(emettre())
finally:
    stop.set()
    t.join()
perdues = emissions - appels["n"]
print(f"émissions {emissions}, signées {appels['n']}, sans signataire {perdues}")
assert perdues == 0, f"{perdues} requête(s) seraient parties SANS signature"
print("SIGNER RACE OK")
