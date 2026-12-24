# ADR 0127 — A "document corpus" job pipeline: from Confluence and SharePoint to an Ecphoria store, permissions included

**Date**: 2026-12-12 · **Status**: accepted (Vincent, 2026-12-14; "knowledge at scale" workstream) ·
**Scope**: `pipelines/corpus/` (code, tests, job and workflow templates), `runtime-images/corpus/` (image),
public documentation · **Builds on**: [ADR 0110](0110-dlt-job-type-pulled-from-git.md) (`dlt` job type pulled from git),
[ADR 0109](0109-jobs-bind-their-connections.md) (job bindings), [ADR 0112](0112-oauth-token-of-an-http-connection-obtained-by-the-run.md)
(OAuth token obtained by the run), [ADR 0126](0126-managed-ecphoria-data-store.md) (the `ecphoria` store)

## Context

A customer wants an external client (assistants, agents) to answer from **its** documents: hundreds of thousands of
Confluence pages and SharePoint files, with **the source's permissions**. A person must find, through
search, only what they could already read at the source. The target store is a platform-managed Ecphoria (ADR 0126),
which filters each read by the permissions carried by the document.

So for each source one must: list, download, convert to text, clean, compute who is allowed to read, load,
and keep permissions up to date without reloading everything.

## Decision

### 1. A job pipeline, not a connector in the index

The pipeline is **a set of `dlt` jobs** (ADR 0110) pulled from this repository, chained by workflows. It does not live in
the index, for four reasons:

- the index knows nothing of the world beyond its document API: it has no source credentials, nor any reason to hold them. Here,
  the credentials belong **to the project** and arrive through connection bindings (ADR 0109, 0112);
- the platform already provides what high-volume processing requires: bounded execution, retries, scheduling, log,
  quotas, run metrics, permissions by job identity;
- computing permissions requires each source's own APIs; this knowledge must not enter the index, which remains
  reusable and names no consumer;
- the pipeline remains usable against an Ecphoria outside the platform (an `http` binding carrying `ECPHORIA_BASE_URL` and
  `ECPHORIA_API_KEY`).

### 2. Five steps

| Step (`python -m graal_corpus.<step>`) | Role |
|---|---|
| `extract` | inventory (Confluence) or delta (SharePoint), raw bytes, metadata, flattened permissions |
| `clean` | conversion to Markdown, OCR fallback, boilerplate, exact duplicates and near-duplicates, language, reason for each rejection |
| `load` | send to Ecphoria, in batches: ACLs, then expirations, then content |
| `acl_refresh` | rereads permissions only and pushes the ACLs, without reindexing (hourly workflow) |
| `verify` | compares the manifest counts with `GET /documents/stats` |

A step works on **one container** (a Confluence space, or `<siteId>/<driveId>`). The work is stored in the project's object
store (`s3` binding): `raw/<sha256>` (original bytes), `clean/`, `manifests/…jsonl` (the current truth, one
line per document) and `state/` (cursor, lock). The Parquet tables published by dlt are a reflection of it for analysis.
Two workflows: `corpus-sync` (nightly: extract, clean, load of each container, then verify) and `corpus-acl-refresh`
(hourly).

### 3. The permission model

- **Intersection of layers, union within a layer.** A document is readable by those that **each** of its layers admits
  (Confluence: space, then page and ancestor restrictions; SharePoint: library, folders, file). A layer
  is the union of its entries.
- **Flattening into people.** The result is a list of `user:<lowercase email>`. `group:<id>` is only emitted for
  a pure union (a single restrictive layer). Source groups are expanded into members.
- **Fail closed.** `[]` (visible to nobody) as soon as a layer is empty or unreadable; never `null` by default. `null`
  (unrestricted) only if the source says "public within the organization" **and** `CORPUS_PUBLIC_AS_UNRESTRICTED=1`;
  otherwise `["org:all"]`. An unresolved entry is never emitted: it is counted (`acl_unresolved`) and opens nothing.
- **Principal vocabulary** (opaque to Ecphoria, compared exactly, lowercased on emission): `user:<email>`,
  `group:<directory object id>`, `atlassian:<accountId>` (an email hidden on the Confluence side), `org:all`.
- **Exact per-file reading, by default.** The permissions of **each** SharePoint file are read
  (`CORPUS_FILE_PERMISSIONS=always`), one call per file: it is the only exact mode. `auto` (folder permissions, plus
  those of shared or sampled files) and `never` (folders only) save calls **at the price of possible
  over-sharing**: a file with unique permissions narrower than its folder, not shared and outside
  the sample, is indexed with the folder's. The choice of sampling belongs to the operator, knowingly.
- Sharing links whose scope is not "specific users" (anonymous link, organization link) are **ignored and
  counted** (`ignored_links`), never translated into a permission.
- **Duplicates**: two documents are only duplicates if their ACLs are identical: a visible document is never hidden
  behind a restricted one.

### 4. Runs bounded in duration and resumable, not a renewed token

The OAuth token of a binding is **not renewed during a run** (about one hour for Entra). Rather than giving the run
the means to obtain a new one, each step **stops by itself**: at `CORPUS_MAX_RUNTIME_MINUTES` (45 by default) or
before the announced expiry of the token, and the next run resumes where the step stopped. A stop on the time limit
is a **partial success**, not a failure. The job's timeout (`timeout_seconds`) stays above the limit. A container
lock avoids two simultaneous steps (exit code 75 for the second).

### 5. Idempotence by hash

Replaying doubles nothing: content is addressed by its SHA-256; `load` only sends what changed, according to the hashes
of the content, the ACL and the facets recorded in the manifest; a second identical run writes nothing. Deleted or
rejected documents are expired. Revocations go **before** content (ACLs, expirations, then content).

## Accepted limits

1. **Confluence Cloud only** (API v2).
2. **Confluence attachments out of scope.**
3. **SharePoint deletions**: seen by `extract` (the delta), **not** by `acl_refresh`: a deleted file is only expired
   at the next `extract` pass.
4. **Non-nominative sharing links ignored and counted** (§3), never converted into a permission.
5. **`fra+eng` OCR only** (`CORPUS_OCR_LANGUAGES`).
6. **Licenses of the 81 locked packages listed, not audited** (2026-12-12, `runtime-images/corpus/licenses.py`, based on
   what each package declares): 78 permissive, 2 weak copyleft (`certifi`, `orjson`, MPL-2.0), 1 with an
   ambiguous declaration (`python-dateutil`); table in `runtime-images/README.md`. A listing is not a legal review.
7. **No real tenant called.** Confluence, Microsoft Graph and Ecphoria are **simulated**, based on the APIs' documentation
   (`httpx.MockTransport`); the real shapes of permissions, restrictions, groups and delta are to be checked at the
   first real trial (list in `pipelines/corpus/README.md`).
8. **`runtime-images/corpus` image**: built and signed by CI on 2026-12-13, with no critical vulnerability, `smoke.sh`
   green (real OCR included). tesseract is compiled there without libarchive, which pulled a vulnerable version of libxml2.
9. **A single run on a cluster** (2026-12-13): the steps ran in **one** `dlt` job (`tests/live_job.py`), with the
   git clone, the CI image and a three-node Ecphoria store bound as `destination`, but on simulated sources and
   pod-local storage. Neither the five separate jobs, nor the two workflows, nor the `s3` binding ran there. This run
   found two template defects, fixed: `python_path` (read from the repository root) and the connection to the git host.
10. **Scale test benches are synthetic**: no real volume has been processed.
11. The container lock is a state object (3 h lifetime), exclusive by conditional write: checked on real
    Ceph RGW (19.2.0, 20.2.4) and SeaweedFS (4.47), not on AWS S3. This check found a defect, fixed: Ceph 19.2.0
    refuses the quoted ETag in `If-Match`, so an expired lock was never taken over there.

## Options rejected

- **A connector in the index**: see §1.
- **Renewing the token during the run**: gives the run one more power (a renewal secret) for no gain, resumption
  being required already.
- **Reading permissions per folder only**: fewer calls, but silent over-sharing; kept as an explicit
  option, not as a default.
- **Translating a broad sharing link into `org:all`**: would open more than what the source guarantees.

## Consequences

- The pipeline is installed through templates (`pipelines/corpus/deploy/`): five jobs and two workflows to instantiate, validated
  against the OpenAPI contract by `tests/test_deploy_payloads.py`. Public guide: "A document corpus in an Ecphoria
  store".
- Project prerequisites: an `ecphoria` store (ADR 0126) **whose image is pinned by the operator**, the source
  credentials held by the project (`http` bindings), an object store (`s3` binding), an `http` connection to the git repository host and the pipeline image.

## Not verified

Any real call to Confluence or Graph, the `s3` binding and the workflows on a cluster, behavior under real volume.
