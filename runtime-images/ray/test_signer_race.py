# SPDX-License-Identifier: Apache-2.0
"""Race in the remote signature of pyiceberg 0.12.0 (observed on dev on 2026-10-05).

`pyiceberg.io.fsspec._s3` does, on EVERY call, `unregister` then `register_last` of the signer on
the S3 client, and this client is SHARED between threads (fsspec instance cache). A request emitted
by another thread between the two leaves without a signature: RGW sees it as `anonymous` and answers 403
(one second Iceberg append out of two failed). This test emits `before-sign.s3` in a loop while
another thread calls `_s3` again: each emission must find the signer. Red without the fix.
"""
import asyncio
import threading

import pyiceberg.io.fsspec as m
from botocore import UNSIGNED
from botocore.awsrequest import AWSRequest
from pyiceberg.io import S3_ENDPOINT, S3_REGION, S3_SIGNER

calls = {"n": 0}


class Counter_(m.S3RequestSigner):
    def __call__(self, request, **_):
        calls["n"] += 1


m.SIGNERS["GraalCounter"] = Counter_
props = {S3_SIGNER: "GraalCounter", S3_ENDPOINT: "http://127.0.0.1:1", S3_REGION: "us-east-1"}
fs = m._s3(props)
stop = threading.Event()


def rebinder():
    while not stop.is_set():
        m._s3(props)


t = threading.Thread(target=rebinder)
t.start()
emissions = 50_000


async def issue():
    # The aiobotocore emitter is asynchronous: each emission is awaited, as in a real send.
    for _ in range(emissions):
        query_text = AWSRequest(method="PUT", url="http://127.0.0.1:1/b/t_x/k")
        query_text.auth_path = "/b/t_x/k"
        query_text.context = {}
        await fs.s3.meta.events.emit("before-sign.s3.PutObject", request=query_text, signature_version=UNSIGNED,
                                      region_name="us-east-1", signing_name="s3", operation_name="PutObject",
                                      request_signer=None)
        await asyncio.sleep(0)


try:
    asyncio.run(issue())
finally:
    stop.set()
    t.join()
lost_count = emissions - calls["n"]
print(f"emissions {emissions}, signed {calls['n']}, without signer {lost_count}")
assert lost_count == 0, f"{lost_count} request(s) would have been sent WITHOUT a signature"
print("SIGNER RACE OK")
