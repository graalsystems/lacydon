# SPDX-License-Identifier: Apache-2.0
# Étape « pipeline dlt réel » de smoke.sh et de smoke-local.sh (lu sur l'entrée standard).
import dlt
from dlt.destinations import filesystem

@dlt.resource(name="docs", write_disposition="append")
def docs():
    yield from ({"id": i, "path": f"p/{i}"} for i in range(50))

pipe = dlt.pipeline(
    pipeline_name="smoke",
    destination=filesystem(bucket_url="file:///tmp/out"),
    dataset_name="corpus",
)
info = pipe.run(docs(), loader_file_format="parquet")
assert not info.has_failed_jobs
print("rows", pipe.last_trace.last_normalize_info.row_counts.get("docs"))
