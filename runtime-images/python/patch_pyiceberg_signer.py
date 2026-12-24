# SPDX-License-Identifier: Apache-2.0
"""Fix of pyiceberg 0.12.0 applied at build time (2026-10-06): the racing remote S3 signature.

`pyiceberg.io.fsspec._s3` does, on EVERY call, on the file system's S3 client:

    fs.s3.meta.events.unregister(event_name, unique_id=1925)
    fs.s3.meta.events.register_last(event_name, event_function, unique_id=1925)

But fsspec caches instances: a single `S3FileSystem`, hence a single client, serves all
threads (checked in the image). A request emitted by another thread between the two lines leaves WITHOUT a
signature, since the configuration disabled the AWS signer (`UNSIGNED`) in favor of the remote
signer. Measured on dev on 2026-10-05: RGW sees the PUT of a manifest as `anonymous` and answers 403, from
the second append of a table on (the read of the existing manifests then runs in parallel).
`test_signer_race.py` reproduces it (25,591 emissions out of 50,000 without a signer).

Fix: the signer is bound ONCE per client, by a stable dispatcher that reads the current
signer; later calls of `_s3` replace the latter by an assignment (atomic), without
ever removing the handler. If s3fs recreates its client, the dispatcher is bound to the new one on the next call of `_s3`.
The build FAILS if the expected text is no longer there (pyiceberg version changed): then reread the
upstream code, and remove this fix if it is fixed.
"""
import pathlib
import sys

import pyiceberg
import pyiceberg.io.fsspec as module

EXPECTED = """    for event_name, event_function in register_events.items():
        fs.s3.meta.events.unregister(event_name, unique_id=1925)
        fs.s3.meta.events.register_last(event_name, event_function, unique_id=1925)
"""

REPLACEMENT = """    for event_name, event_function in register_events.items():
        _graal_bind_signer(fs, event_name, event_function)
"""

HELPER_CODE = '''

# ── graal (2026-10-06): signer binding without a race window; runtime-images/python/
# patch_pyiceberg_signer.py explains why. One dispatcher per (client, event), never removed.
import threading as _graal_threading

_GRAAL_LOCK_SIGNER = _graal_threading.Lock()


def _graal_bind_signer(fs, event_name, event_function):
    with _GRAAL_LOCK_SIGNER:
        links = fs.__dict__.setdefault("_graal_signers", {})
        link = links.get(event_name)
        client = fs.s3
        if link is None or link["client"] is not client:
            link = {"client": client, "signer": event_function}

            def repartiteur(_link=link, **kwargs):
                return _link["signer"](**kwargs)

            client.meta.events.unregister(event_name, unique_id=1925)
            client.meta.events.register_last(event_name, repartiteur, unique_id=1925)
            links[event_name] = link
        else:
            link["signer"] = event_function
'''

if pyiceberg.__version__ != "0.12.0":
    sys.exit(f"pyiceberg {pyiceberg.__version__}: the fix targets 0.12.0 — reread the upstream code")
file_or_url_path = pathlib.Path(module.__file__)
text_value = file_or_url_path.read_text(encoding="utf-8")
if text_value.count(EXPECTED) != 1:
    sys.exit(f"{file_or_url_path}: the expected binding block is missing — fix not applicable")
file_or_url_path.write_text(text_value.replace(EXPECTED, REPLACEMENT) + HELPER_CODE, encoding="utf-8")
print(f"pyiceberg {pyiceberg.__version__}: S3 signer binding fixed ({file_or_url_path})")
