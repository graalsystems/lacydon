# corpus — pipeline for large document corpora

Extracts documents and their permissions from Confluence Cloud and SharePoint (Microsoft Graph),
cleans them, then loads them into an Ecphoria data store through its document API. It is reusable:
it knows nothing about the store but this API and names no consumer of the index.

It runs as jobs of type `dlt` (ADR 0110): the platform clones this repository, then runs
`python -m graal_corpus.<step>`. Deployment (jobs, workflows, bindings): `deploy/README.md`.
Execution image: `runtime-images/corpus/`.

## Stages

A stage works on one container (a Confluence space, or `<siteId>/<driveId>` for SharePoint).
A SharePoint library can be limited to folders (`CORPUS_SHAREPOINT_FOLDERS`): everything is listed, only
the files in scope are downloaded; a file whose folder chain is incomplete is discarded
(`unscoped` in the summary). Changing the scope triggers a full pass, which removes the files that left it.
Target: `target=<source>/<container>` as an argument, or `CORPUS_SOURCE` + `CORPUS_CONTAINER`.

| Module | Role |
|---|---|
| `graal_corpus.extract` | inventory (Confluence) or delta (SharePoint), raw bytes, metadata, flattened permissions |
| `graal_corpus.clean` | conversion to Markdown, language, boilerplate, exact duplicates and near-duplicates |
| `graal_corpus.load` | sending to Ecphoria: ACL, then expirations, then content |
| `graal_corpus.acl_refresh` | re-reads only the permissions, recomputes the ACLs, detects deleted files, pushes it all (hourly workflow) |
| `graal_corpus.verify` | compares the manifest counts (documents, restricted) with `/documents/stats`; requires the write key |
| `graal_corpus.containers` | lists the containers (`target=confluence`, or `target=sharepoint site=<siteId>`) |

Exit codes: 0 success (a stop on the time limit is a partial success: the resume continues
where the stage stopped), 1 error (authentication failure, failed requests), 2 configuration,
3 discrepancy found by `verify`, 75 container already locked by another execution. Each stage
prints a JSON summary on standard output.

Extraction is limited in time (`CORPUS_MAX_RUNTIME_MINUTES`, 45 by default): the OAuth token
of a binding is never renewed during a run (about one hour for Entra). The stage also stops
before the announced expiry of the token (`_TOKEN_EXPIRES_AT`).

## Storage

An object store (`s3://` in production through the `STORE` binding, `file://` in tests):

| Key | Content |
|---|---|
| `raw/<sha256>` | original bytes, content-addressed |
| `converted/<sha256>.md` | conversion cache (by original bytes) |
| `clean/<path>.md` | cleaned Markdown |
| `manifests/<source>/<container>.jsonl` | the current truth: one line per document (fields below) |
| `state/<source>/<container>.json` and `.lock` | delta cursor, lock (exclusive creation, see "Container lock") |
| `tables/corpus/<table>/*.parquet` | observation tables published by dlt (documents, permissions, rejects, runs) |

The manifests are authoritative; the Parquet tables are a reflection for analysis (`CORPUS_TABLES=0`
disables them, their failure never fails a stage). Fields of a manifest line: `path`, `source`,
`container`, `title`, `url`, `author`, `labels`, `mime`, `modified_at`, `version`, `raw_sha256`,
`raw_size`, `meta`, `acl`, `acl_unresolved`, `acl_checked_at`, `clean`, `loaded`, `load_error`,
`deleted_at` (details in `src/graal_corpus/manifest.py`).

Document paths (stable, never the title): `confluence/<site host>/<space key>/<page id>`
and `sharepoint/<siteId>/<driveId>/<itemId>`.

## Permissions

Model: a document's permission is the intersection of its layers (space then page and ancestor
restrictions for Confluence; library then folders then file for SharePoint); a
layer is the union of its entries. The result is flattened into users (`user:<lowercase
email>`); `group:<id>` is only emitted for a pure union (a single restrictive layer).
Principals: `user:`, `group:`, `org:all`, or `null`.

Fail closed: `[]` (nobody sees) as soon as a layer is empty or unreadable; never `null` by
default. `null` (unrestricted) only if the source says "public within the organization" AND
`CORPUS_PUBLIC_AS_UNRESTRICTED=1`; otherwise `["org:all"]`. An email masked on the Confluence side becomes
`atlassian:<accountId>`. Unresolved entries are counted (`acl_unresolved`) without being emitted.

SharePoint permissions: by default (`CORPUS_FILE_PERMISSIONS=always`) the permissions of each
file are read, one call per file: this is the only exact mode. `auto` saves calls at the price
of a risk of over-sharing, to be chosen only knowingly: the permissions of the parent folder
are read once per run, and those of a file only if it carries the `shared` facet or if it is
one of the first `CORPUS_PERMISSION_PROBE` files of its folder (a divergence marks the folder
as divergent, and all its files are then read). With `never`, only folders count. Sharing links whose scope is not "specific people" are
ignored and counted (`ignored_links`).

Optional mapping file (`CORPUS_PRINCIPAL_OVERRIDES`, JSON): `principals` (source principal
key to list of C1 principals) and `m365_groups` (SharePoint site group to Microsoft 365
group), for what the API does not resolve on its own.

Files deleted at the source: `acl_refresh` sees them in every mode. In `always`, re-reading the
permissions of each file returns a 404. In `auto` and `never`, where a file's permissions are deduced from
its folder, existence is established without a call per file: `acl_refresh` reads the library delta
from the `delta_link` recorded by `extract` (one request per page of changes) and removes its
`deleted` items, a deleted folder taking its files with it. The cursor is never advanced or written: `extract`
remains its sole owner. Without `delta_link` (first run, interrupted sweep) or if the delta has expired
(404, 410), fallback to one `GET /drives/{d}/items/{id}?$select=id` per file, a 404 meaning deletion.
The file is then marked deleted then expired by the load, without resending any document.

## Cleaning

- Conversion in child processes (`fork`) with a timeout and a forced kill (`CORPUS_CONVERT_TIMEOUT_S`,
  `CORPUS_CONVERT_MEMORY_MB`, `CORPUS_CLEAN_WORKERS`): a booby-trapped file does not freeze the stage.
- Formats: html, docx, pptx, xlsx, pdf (MarkItDown), plain text, images. A PDF without text, or an
  image, goes through OCR (pypdfium2 + tesseract, `CORPUS_OCR_LANGUAGES`, `CORPUS_OCR_MAX_PAGES`); if
  tesseract is absent the document is rejected `needs_ocr`, and retried when it appears.
- Reject reasons: `too_large` (`CORPUS_MAX_RAW_MB`), `unsupported_type`, `convert_error`,
  `convert_timeout` (these four are final), `needs_ocr`, `too_short` (`CORPUS_MIN_CHARS`),
  `boilerplate_only`, `duplicate`, `near_duplicate`. `CORPUS_CLEAN_FORCE=1` replays everything.
- Boilerplate: a line present in more than `CORPUS_BOILERPLATE_THRESHOLD` of the container's
  documents (at least `CORPUS_BOILERPLATE_MIN_DOCS` documents) is removed; code blocks are
  left intact.
- Duplicates: exact identity of the Markdown, then 64-bit simhash over word trigrams, Hamming
  distance at most `CORPUS_SIMHASH_DISTANCE` (3), banded index (exact by the pigeonhole principle),
  only for texts of at least `CORPUS_NEAR_DUP_MIN_CHARS` characters. Two documents are only
  duplicates if their ACLs are identical: a visible document is never hidden behind a
  restricted one. The most recent is kept (tie: the smallest path).
- Language: common-word heuristic (fr, en, de, es, it, pt, nl, otherwise `und`), without dependency.

## Loading

`load` sends in batches (at most 200 documents and 8 MB, `CORPUS_LOAD_BATCH_DOCS`,
`CORPUS_LOAD_BATCH_MB`), in this order: ACL (`CORPUS_ACL_BATCH`), expirations
(`CORPUS_EXPIRE_BATCH`), content; revocations therefore go before everything. It only resends what has
changed (fingerprints of the content, ACL and facets in `loaded`). Per-document errors:
`load_error`, retried on the next run. Target project: `CORPUS_ECPHORIA_PROJECT` (`kb`), targeted
section size: `CORPUS_TARGET_CHARS`. `verify` tolerates a gap of `CORPUS_VERIFY_TOLERANCE` documents.

## Verification

`verify` compares, at project level, `documents`, `by_source`, `by_container` and `restricted` of
`GET /documents/stats` with the manifests. `restricted` counts distinct documents whose ACL is not null,
an empty ACL `[]` included (nobody sees: it is the most restricted); on the manifest side, the **loaded**
ACL (`loaded.acl_sha256`) is counted, because the manifest ACL may be ahead as long as `load` has not run. A
gap in `restricted` is a drift like any other (code 3). With a `source/container` target, only
`by_container` is compared: the statistics have no per-container `restricted`.

**`verify` requires the write key** (`destination` role of the `ECPHORIA` binding, also valid with a service
or administration key). A read-only key only sees unrestricted documents, so its counts
are truncated. When the counts received are exactly those of a reader's view (`restricted = 0` while
restricted documents are expected, and `documents` lower than expected by that same number), `verify` fails with
a clear configuration message (code 2) instead of reporting a drift. The detection is heuristic: a
read-only key in a project without any restricted document cannot be recognized, but then its counts
are exact.

## Container lock

Each stage takes `state/<source>/<container>.lock` (lifetime 3 h, same fields `run_id`, `stage`,
`expires_at` as before: a run of a previous version remains compatible). Acquisition is exclusive when the
storage can write conditionally: creation with `If-None-Match: *` on S3 (`pipe_file(..., mode="create")` of
s3fs), `os.link` of a complete file locally. An expired or unreadable lock is taken over by a conditional
replacement (`If-Match` on the ETag read on S3; re-read then atomic rename locally, with a window of
a few microseconds), never by a blind PUT; if another run took it over first, it is re-read. If the storage
refuses conditional writes (`NotImplemented`, unknown parameter), the stage falls back to the previous check-then-write
and the log carries, once per run, a `lock_not_exclusive` warning that names the risk.
The lock is only released if it is still the run's own (a lock taken over after expiry is not deleted).

## Variables

Connection bindings (ADR 0109, 0112), default prefixes: `CONFLUENCE_*` and `GRAPH_*` (`http`
binding, source role), `STORE_*` (`s3` binding, destination role), `ECPHORIA_BASE_URL`,
`ECPHORIA_API_KEY`, `ECPHORIA_TENANT`, `ECPHORIA_SSLROOTCERT` (Ecphoria data store). The prefixes are
changed through `CORPUS_PREFIX_CONFLUENCE`, `CORPUS_PREFIX_GRAPH`, `CORPUS_PREFIX_ECPHORIA`,
`CORPUS_PREFIX_STORE`.

The address of an `http` connection has no path (the platform refuses one): `https://graph.microsoft.com` (the pipeline
appends `/v1.0`) and `https://<site>.atlassian.net`. Getting access at Atlassian and Microsoft: public guide
`docs/site/en/guides/document-corpus.md`, "Get access to the source".

Order of precedence of the settings: environment, then `GRAAL_WORKFLOW_PARAMETERS` (JSON), then the
`key=value` arguments (the last one wins).

| Variable | Default | Role |
|---|---|---|
| `CORPUS_STORAGE_URL` | `STORE` binding | root of the object store (`file:///tmp/corpus` for a local trial) |
| `CORPUS_SOURCE` | | `confluence` or `sharepoint` |
| `CORPUS_CONTAINER` | | space key, or `<siteId>/<driveId>` |
| `CORPUS_SITE` | | SharePoint site, for `graal_corpus.containers` |
| `CORPUS_ECPHORIA_PROJECT` | `kb` | data store project |
| `CORPUS_TARGET_CHARS` | 1500 | targeted section size |
| `CORPUS_LOAD_BATCH_DOCS` | 200 | documents per batch (capped at 200) |
| `CORPUS_LOAD_BATCH_MB` | 8 | size of a batch (capped at 8) |
| `CORPUS_ACL_BATCH` | 500 | ACL updates per call |
| `CORPUS_EXPIRE_BATCH` | 200 | expired paths per call |
| `CORPUS_MAX_RUNTIME_MINUTES` | 45 | maximum duration of a stage |
| `CORPUS_MAX_PAGES` | 100000 | ceiling of inventory pages (beyond: incomplete) |
| `CORPUS_HTTP_MAX_RETRIES` | 6 | retries on 429, 5xx, network errors (`Retry-After` honored) |
| `CORPUS_HTTP_TIMEOUT` | 60 | request timeout, in seconds |
| `CORPUS_EXTENSIONS` | docx,pptx,xlsx,pdf,html,htm,md,markdown,txt,csv,rst,png,jpg,jpeg,tif,tiff | SharePoint extensions retained |
| `CORPUS_MAX_RAW_MB` | 50 | maximum size of a file |
| `CORPUS_SHAREPOINT_FOLDERS` | | folders to keep, separated by `\|` (`Procedures\|Training/2026`), case ignored; empty = the whole library |
| `CORPUS_SHAREPOINT_EXCLUDE_FOLDERS` | | folders to discard, same form; takes precedence over the previous list |
| `CORPUS_CONFLUENCE_SITE_HOST` | binding host | site host in the paths; mandatory with `CORPUS_CONFLUENCE_CLOUD_ID` |
| `CORPUS_CONFLUENCE_CLOUD_ID` | | cloudId of the site: calls go through `<binding>/ex/confluence/<cloudId>` (scoped token, Atlassian service account; binding to `https://api.atlassian.com`) |
| `CORPUS_CONFLUENCE_ORG_GROUPS` | | ids of Confluence groups equivalent to the whole organization |
| `CORPUS_FILE_PERMISSIONS` | `always` | `always` (exact), `auto` or `never` (fewer calls, possible over-sharing) |
| `CORPUS_PERMISSION_PROBE` | 2 | files probed per folder, in `auto` mode |
| `CORPUS_MAX_GROUP_MEMBERS` | 50000 | beyond, the group is unresolved |
| `CORPUS_PRINCIPAL_OVERRIDES` | | path of the mapping file |
| `CORPUS_PUBLIC_AS_UNRESTRICTED` | 0 | `1`: "public" becomes `null` instead of `org:all` |
| `CORPUS_MIN_CHARS` | 100 | below: `too_short` |
| `CORPUS_MAX_MARKDOWN_CHARS` | 2000000 | beyond, the document is rejected `too_large` |
| `CORPUS_CONVERT_TIMEOUT_S` | 120 | timeout of a conversion |
| `CORPUS_CONVERT_MEMORY_MB` | 0 | memory limit of a child (0: none) |
| `CORPUS_CLEAN_WORKERS` | 2 | parallel conversions |
| `CORPUS_BOILERPLATE_THRESHOLD` | 0.5 | frequency beyond which a line is boilerplate |
| `CORPUS_BOILERPLATE_MIN_DOCS` | 8 | minimum documents to judge boilerplate |
| `CORPUS_SIMHASH_DISTANCE` | 3 | Hamming distance of near-duplicates |
| `CORPUS_NEAR_DUP_MIN_CHARS` | 300 | minimum length for near-duplicate search |
| `CORPUS_OCR_LANGUAGES` | `fra+eng` | tesseract languages |
| `CORPUS_OCR_MAX_PAGES` | 30 | OCR pages per PDF |
| `CORPUS_CLEAN_FORCE` | 0 | replays the cleaning of the whole container |
| `CORPUS_TABLES` | 1 | publish the Parquet tables |
| `CORPUS_VERIFY_TOLERANCE` | 0 | gap tolerated by `verify` |

## Running by hand (local storage)

```sh
cd pipelines/corpus
export UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus   # outside the repository
uv sync
export CORPUS_STORAGE_URL=file:///tmp/corpus CORPUS_SOURCE=confluence CORPUS_CONTAINER=ENG
export CONFLUENCE_BASE_URL=https://<site>.atlassian.net CONFLUENCE_AUTH_HEADER='Basic …'
export ECPHORIA_BASE_URL=http://<host>:8432 ECPHORIA_API_KEY=<key>
for step in extract clean load verify; do PYTHONPATH=src uv run python -m graal_corpus.$step; done
# or, with the target as an argument: python -m graal_corpus.extract target=confluence/ENG
# SharePoint: CORPUS_SOURCE=sharepoint CORPUS_CONTAINER=<siteId>/<driveId> and GRAPH_AUTH_HEADER='Bearer …'
```

## Tests

```sh
cd pipelines/corpus && UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus uv run pytest -q
```

The sources (Confluence, Graph) and Ecphoria are simulated (`src/graal_corpus/fakes/`, on
`httpx.MockTransport`). The end-to-end test replays extract, clean, load and verify against the fake
Ecphoria. The same scenario can run against a real Ecphoria (ignored otherwise):

```sh
CORPUS_LIVE_ECPHORIA_URL=http://<host>:8432 CORPUS_LIVE_ECPHORIA_KEY=<writer key> \
  [CORPUS_LIVE_ECPHORIA_SERVICE_KEY=<service key>  CORPUS_LIVE_ECPHORIA_TENANT=<tenant> \
   CORPUS_LIVE_ECPHORIA_SSLROOTCERT=<ca.pem>] \
  UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus uv run pytest -q tests/test_live.py -s
```

The project is unique per execution (`corpus-live-<hex>`) and the documents created are expired at the end.
Without a `service` key, the search assertions are skipped.

S3 storage has its own test, also ignored by default (the bucket already exists, everything is written under a unique
prefix then erased):

```sh
CORPUS_LIVE_S3_ENDPOINT=http://<host> CORPUS_LIVE_S3_BUCKET=<bucket> CORPUS_LIVE_S3_KEY=<key> \
  CORPUS_LIVE_S3_SECRET=<secret> uv run pytest -q tests/test_live_s3.py
```

On the platform, the same scenario is launched as a `dlt` job: `file` `tests/live_job.py`, test data store bound
as `destination` with the prefix `ECPHORIA`, test service key in `env`.

## What is not proven

The sources are simulated, according to the API documentation: no real Confluence or Microsoft 365 tenant
has been called. Ecphoria, however, is real in `tests/test_live.py` and `tests/live_job.py`. To be checked at the
first real trial:

- Confluence, seen on 2026-12-14 in anonymous read on a public site: `GET /spaces`, `/spaces/{id}/pages`,
  `/spaces/{id}/permissions` (v2) and `/content?expand=restrictions…` (v1) answer 200 with the fields the code reads. This
  last call is no longer in Atlassian's v1 reference: it may disappear.
- Confluence: shape of `GET /spaces/{id}/permissions` (v2, operation `read`); shape and truncation of the
  `expand=restrictions.read.restrictions.user,group` of the bulk v1 `/content`; `include-labels=true`
  on the v2 page; group identifier in restrictions; folder-type ancestors
  (`/folders/{id}`); visibility of emails (`/user?accountId=`); "whole organization" groups
  declared by hand by id; attachments out of scope; one body call per modified page.
- Graph: delta `eTag` as version, `shared` facet, `grantedToV2` / `grantedToIdentitiesV2`,
  formats of site claims, discovery of a site's M365 group by `mailNickname`, owner/member
  mapping, unresolved `Visitors`, `#EXT#` UPN, download redirect without
  `Authorization` header.
- `auto` and `never` modes of `CORPUS_FILE_PERMISSIONS`: a file with unique permissions narrower
  than its folder, not shared and outside the probed sample, is indexed with the folder's
  permissions (over-sharing). The default `always` does not have this risk, at the price of one call per file.
- Deletion detection by `acl_refresh` in `auto` and `never` modes: only simulated. To be checked at the
  first real trial that the Graph delta, re-read from `extract`'s `delta_link`, does report `deleted` for
  a deleted file, and what it reports for files under a deleted folder (the code only assumes
  the cited folder; deeper files are picked up by the 404 of their parent folder). A file
  deleted then restored before the run is not seen as deleted.
- Boilerplate is recomputed at each cleaning; an already cleaned document only changes if it is
  reconverted.
- The container lock is exclusive through conditional writes (see "Container lock"). Verified by
  `tests/test_live_s3.py` on real servers (Ceph RGW 19.2.0 and 20.2.4, SeaweedFS 4.47): twelve simultaneous
  writers, a single winner, at creation as at takeover. Not verified on AWS S3. A server that ignored
  the header without refusing it would give a non-exclusive lock without the fallback signaling it: run this test on any
  other server. Replacing an expired lock is only exact on S3; locally it leaves a window of a few microseconds. The `fork` of the conversions happens with native threads already present (pyarrow, pandas):
  the corresponding warning is ignored in the tests.
- `verify` compares `restricted` (see "Verification"), according to an established behavior of the real server (distinct
  documents, `[]` counted, full counts only for write, service and administration keys)
  and observed with the write key of a real data store (2026-12-13). The detection of a read-only key is a
  heuristic.
- The delivery of task parameters through `GRAAL_WORKFLOW_PARAMETERS` or through arguments is assumed
  (both are read).
- The five separate jobs, the two workflows and the `s3` binding have not run on a cluster. The complete scenario
  ran there on 2026-12-13 in a single `dlt` job (`tests/live_job.py`), `ecphoria` data store bound as `destination`,
  simulated sources and storage local to the pod. An `http` binding carrying `ECPHORIA_BASE_URL` and
  `ECPHORIA_API_KEY` remains possible for an Ecphoria outside the platform.
