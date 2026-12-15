---
title: A document corpus in an Ecphoria store
description: "Step-by-step guide: load a customer's Confluence Cloud pages and SharePoint files into a managed Ecphoria store, with the source's permissions, using five jobs and two workflows."
---

**Goal**: make a customer's documents (Confluence Cloud, SharePoint) searchable by hybrid search **with their
permissions**: a person only finds what they could already read at the source. The `corpus` pipeline extracts, cleans,
loads into a managed Ecphoria store, then keeps the permissions up to date.

> **Status, read this first.** The full scenario has run on a cluster, against a real Ecphoria store, with **simulated**
> sources. **No real Confluence or Microsoft 365 tenant has been read yet**: start with one test space and one test site. The
> section [What is not proven](#what-is-not-proven) gives the rest.

## What it is for

```text
Confluence ─┐                                         ┌─▶ documents + ACLs ─▶ Ecphoria store
            ├─▶ extract ─▶ clean ─▶ load ─▶ verify ───┘                       (search filtered
SharePoint ─┘        └──────▶ acl_refresh (hourly) ────────────────────────────▶ by permissions)
```

| Stage | Role |
|---|---|
| `extract` | lists the documents, downloads the bytes, reads the permissions and flattens them to people |
| `clean` | converts to Markdown (OCR fallback), removes boilerplate and duplicates, records each rejection |
| `load` | sends to Ecphoria: ACLs first, then expirations, then contents |
| `acl_refresh` | re-reads only the permissions and fixes the ACLs, without re-indexing |
| `verify` | compares the manifests' counts with Ecphoria's; exit code 3 on a discrepancy |

## Prerequisites

- a **`ecphoria`** managed store in the project, deployed: the engine is available only if the platform operator has set
  its image (otherwise creation answers 501); see [Managed stores](/en/docs/data-platform/data-and-sql);
- **access to the source**: see [Get access to the source](#get-access-to-the-source);
- an **object store** for the working files (an `s3` connection of the project: bytes, Markdown, manifests);
- the **pipeline image**, built from `runtime-images/corpus`;
- a git repository holding `pipelines/corpus` (the `dlt` job clones it), and an **infrastructure** to schedule on.

## Get access to the source

To do once, by an administrator of each tool. For a first attempt, keep to **one** Confluence **space** and **one** SharePoint
**site**, with two people whose rights differ, to check the filtering.

### Confluence Cloud

1. **Create a dedicated Atlassian account** (for example `corpus-reader@your-domain`) and give it access to Confluence. It uses
   one licence. Do not use a person's account.
2. **Let it read the test space**: *Space settings* → *Users* → *Add people*, role **Viewer**. Check that no group gives it
   more.
3. **Restricted pages**: a view restriction excludes this account too. A page it cannot see is not indexed. Add it to the
   restriction of the pages to include.
4. **Create its token**: signed in with that account, open
   <https://id.atlassian.com/manage-profile/security/api-tokens> → *Create API token* (the token **without** scopes), and choose an
   expiry. The token is shown only once.
5. **Visible emails**: rights are matched by email. If a person's profile hides theirs, they are known as
   `atlassian:<accountId>` and find nothing with their email alone. For the attempt, check that both people show it to the
   organization.

Check from a workstation (`curl` asks for the token):

```bash
curl -s -u 'corpus-reader@your-domain' 'https://<site>.atlassian.net/wiki/api/v2/spaces?limit=5'
```

The answer must name the test space, and only the spaces this account can read.

**Variant: Atlassian service account** (*Atlassian Administration* → *Directory* → *Service accounts*). Its tokens always have
scopes and go through another address: a connection to `https://api.atlassian.com`, and in the `env` of the `extract` and
`acl-refresh` jobs, `CORPUS_CONFLUENCE_SITE_HOST=<site>.atlassian.net` and `CORPUS_CONFLUENCE_CLOUD_ID=<cloudId>` (read at
`https://<site>.atlassian.net/_edge/tenant_info`). Scopes: `read:space:confluence`, `read:page:confluence`,
`read:folder:confluence`, `read:content-details:confluence`, `read:group:confluence`, `read:user:confluence`. This variant has
been tried on simulations only: start with the dedicated account.

### SharePoint (Microsoft 365)

1. **Register an application**: <https://entra.microsoft.com> → *App registrations* → *New registration*, single tenant, no
   redirect URI. Note the *Application (client) ID* and the *Directory (tenant) ID*.
2. **Add the permissions**: *API permissions* → *Add a permission* → *Microsoft Graph* → **Application permissions**, then grant
   admin consent.

   | Permission | Why | Reach |
   |---|---|---|
   | `Sites.Selected` | read the files and their permissions | no site until step 4 is done |
   | `GroupMember.Read.All` | know who is in a group | **the whole directory**, read-only |
   | `User.Read.All` | know a person's email | **the whole directory**, read-only |

   The last two cannot be limited to one site. Without them, rights given through groups do not resolve and the documents
   concerned are visible to nobody.
3. **Create a secret**: *Certificates & secrets* → *New client secret*. Copy its **value**: it is shown only once.
4. **Open only the test site** to the application. In PowerShell, with a SharePoint administrator account that is a member of
   the site:

   ```powershell
   Connect-MgGraph -Scopes "Sites.FullControl.All"
   $site = Get-MgSite -SiteId "<tenant>.sharepoint.com:/sites/<site-name>"
   New-MgSitePermission -SiteId $site.Id -BodyParameter @{
     roles = @("read")
     grantedToIdentities = @(@{ application = @{ id = "<CLIENT_ID>"; displayName = "corpus-reader" } })
   }
   $site.Id   # the <siteId> of the containers
   ```

5. **Check the permissions that are read.** For a file shared with several people, compare the answer of
   `GET /drives/{driveId}/items/{itemId}/permissions` with the rights shown in SharePoint. Microsoft states that a caller who is
   not the owner only receives the permissions that apply to it: the `read` role may therefore not be enough, and this has not
   been checked yet. An incomplete list **hides** documents, it never opens any. In that case, repeat step 4 with the
   `fullcontrol` role on that site only: the application could then write to it too, even though the pipeline only reads.

## 1. Create the Ecphoria store

Create an `ecphoria` store in the project. For French and English, the `multilingual` lexical profile is the right
choice: it is **fixed** after creation, like the vector provider. If external clients query the index, declare their keys
**by fingerprint** (`client_keys`, role `service`) and their pods (`external_clients`): those two options can be changed later.

Note the `id` of the `ecphoria` connection the platform creates with the store: that is the one to bind.

## 2. Create the source and storage connections

The base URL of an `http` connection has **no path**: neither `/wiki` nor `/v1.0`. Tokens and secrets go into the "Secret
value" field: the platform seals them and never shows them again.

| Connection | Base URL | Authentication | Other fields |
|---|---|---|---|
| `http` Confluence | `https://<site>.atlassian.net` | Basic | user: the account's email; secret: its API token |
| `http` Microsoft Graph | `https://graph.microsoft.com` | OAuth 2.0, client credentials | token URL `https://login.microsoftonline.com/<TENANT_ID>/oauth2/v2.0/token`; `client_id`; scope `https://graph.microsoft.com/.default`; secret: the client secret |
| `http` SharePoint site | `https://<tenant>.sharepoint.com` | None | opens the file downloads; cite it in the `connections` of the `extract` job |
| `s3` | | | the corpus bucket |

## 3. Create the five jobs

The templates are in `pipelines/corpus/deploy/jobs/` (`extract.json`, `clean.json`, `load.json`, `acl-refresh.json`,
`verify.json`). Each one is a job of type `dlt`:

```json
{
  "name": "corpus-load",
  "timeout_seconds": 7200,
  "max_retries": 0,
  "options": {
    "type": "dlt",
    "repository": { "type": "git", "url": "<URL>", "revision": "main", "username": "<GIT_USER>", "password": "<GIT_TOKEN>" },
    "project_dir": "pipelines/corpus",
    "python_path": "pipelines/corpus/src",
    "module": "graal_corpus.load",
    "docker_image": "<PIPELINE_IMAGE>",
    "env": { "CORPUS_ECPHORIA_PROJECT": "kb", "CORPUS_MAX_RUNTIME_MINUTES": "45", "CORPUS_PUBLIC_AS_UNRESTRICTED": "0" },
    "connections": ["<GIT_REPOSITORY_HTTP_CONNECTION_ID>"],
    "connection_bindings": [
      { "connection_id": "<CORPUS_S3_CONNECTION_ID>", "role": "destination", "prefix": "STORE" },
      { "connection_id": "<ECPHORIA_STORE_CONNECTION_ID>", "role": "destination", "prefix": "ECPHORIA" }
    ]
  }
}
```

Replace the `<…>` markers; remove the bindings of the sources you do not use. For a SharePoint library, `CORPUS_SHAREPOINT_FOLDERS` (folders separated by `|`) limits extraction to some folders,
and `CORPUS_SHAREPOINT_EXCLUDE_FOLDERS` leaves some out: set them **before** the first run when a library mixes
documents to index and sensitive ones. `connections` opens the network to the hosts
that are not bindings: the git repository and, for `extract` with SharePoint, the SharePoint site. The **roles** of the Ecphoria bindings are
fixed: `load` and `acl-refresh` as `destination` (write key), `verify` as `destination` too
(write key: a read-only key does not see restricted documents, so its counts are truncated, and `verify` then refuses to
conclude). The job's identity needs `/datastore/edit` on the store, and the store must belong to the same project. The job timeout stays
above `CORPUS_MAX_RUNTIME_MINUTES`.

```bash
graalctl jobs create --project <PROJECT> -f pipelines/corpus/deploy/jobs/load.json
```

## 4. Create the two workflows

`pipelines/corpus/deploy/workflows/` holds `corpus-sync` (every night: `extract`, `clean`, `load` of each container, four in
parallel, then `verify`) and `corpus-acl-refresh` (every hour: the permissions only). Replace `<ID_INFRASTRUCTURE>` (a cron
schedule requires it) and the `<ID_JOB_…>` `ref`s with the job identifiers. The `containers` input is the list of containers
to process, `<source>/<container>`:

```json
["confluence/ENG", "sharepoint/<siteId>/<driveId>"]
```

Build it with `python -m graal_corpus.containers target=confluence` or
`python -m graal_corpus.containers target=sharepoint site=<siteId>`. The later steps of `corpus-sync` run even if an earlier
one failed (`trigger_rule: all_done`): each step can be resumed.

## 5. First run

Run `corpus-sync` on **a single small container**. Each stage prints a JSON summary: `complete`, `stopped`, document count,
errors. A non-empty `stopped` with `complete: false` is not a failure: see [Operations](#operations). Then `verify` compares
Ecphoria's counts (`documents`, `sections`) with the manifest's.

## Permissions

- A document's permission is **the intersection of its layers**: space, then page and ancestor restrictions for Confluence;
  library, folders, then file for SharePoint. A layer is the union of its entries.
- The result is **flattened to people** (`user:<lowercased email>`); `group:<id>` is emitted only for a pure union. An email
  hidden on the Confluence side becomes `atlassian:<accountId>`.
- **Fail closed**: an empty or unreadable layer gives `[]` (nobody sees it). Never "everyone" by default. An unresolved
  entry opens nothing; it is counted (`acl_unresolved`).
- "Public in the organization" gives `["org:all"]`, and only with `CORPUS_PUBLIC_AS_UNRESTRICTED=1` "unrestricted".
- The permissions of **each SharePoint file** are read by default (`CORPUS_FILE_PERMISSIONS=always`): one call per file, the
  only exact mode. `auto` and `never` save calls **at the price of possible over-sharing** (a file with unique permissions
  narrower than its folder may be indexed with the folder's): choose them knowingly.
- Non-named sharing links (anonymous, organization) are **ignored and counted** (`ignored_links`).

## Operations

**Resuming.** A run is bounded: `CORPUS_MAX_RUNTIME_MINUTES` (45 by default), and the stage stops before the binding's OAuth
token expires (it is never renewed during a run). Stopping on the limit is a **partial success**; the next run resumes
where the stage stopped. Replaying doubles nothing: content is addressed by its SHA-256 and `load` only sends what changed.
If two stages target the same container, the second exits with code 75 (lock).

**Quotas and throughput.** The sources' APIs answer 429: requests are retried (`CORPUS_HTTP_MAX_RETRIES`, 6, honouring
`Retry-After`). `CORPUS_MAX_PAGES` caps the inventory (beyond it: incomplete). `load` batches are bounded (200 documents,
8 MB per batch: `CORPUS_LOAD_BATCH_DOCS`, `CORPUS_LOAD_BATCH_MB`). The `always` permissions mode costs one call per SharePoint
file.

**What to read.** The work is stored in the object store:

| Key | Content |
|---|---|
| `manifests/<source>/<container>.jsonl` | **the current truth**: one line per document (`path`, `acl`, `acl_unresolved`, `clean`, `loaded`, `load_error`, `deleted_at`…) |
| `state/<source>/<container>.json` | delta cursor, lock, summary of the latest runs |
| `tables/corpus/<table>/*.parquet` | a mirror for analysis (dlt): `corpus_documents`, `corpus_permissions`, `corpus_rejections`, `corpus_runs` |

The manifests are authoritative; the Parquet tables mirror them (`CORPUS_TABLES=0` turns them off, and their failure never
fails a stage). `corpus_rejections` says why a document is not loaded (`too_short`, `boilerplate_only`, `duplicate`,
`near_duplicate`, `needs_ocr`, `unsupported_type`, `too_large`, `convert_error`, `convert_timeout`); `corpus_runs` keeps each
stage's summary. For permissions, watch `acl_empty` (documents nobody sees) and `acl_unresolved_docs` in `extract`'s summary.

## What is not proven

- **No real tenant**: Confluence Cloud and Microsoft Graph are simulated from the APIs' documentation. The real
  shapes of permissions, restrictions, groups, the SharePoint delta (`eTag`, `shared` facet) and hidden emails are to be
  checked on the first real attempt (list in `pipelines/corpus/README.md`).
- **The five separate jobs, the two workflows and the `s3` binding** have not run on a cluster: the scenario ran there in a
  single `dlt` job, with local storage.
- The Ecphoria store's optional TLS is proven outside a cluster only; its address is plain http by default.
- **Scale benchmarks are synthetic**: no real volume has been processed.
- **Scope**: Confluence Cloud only; Confluence attachments are out of scope; OCR only knows `fra+eng`.
- SharePoint deletions are seen by `acl_refresh` in every mode (in `auto` and `never` through the library delta, without
  advancing its cursor); this is proven on the simulated Graph only.
- The container lock is exclusive through conditional writes (`If-None-Match`, `If-Match`), checked on Ceph RGW and
  SeaweedFS, not on AWS S3. If the storage refuses it, the pipeline falls back to a best-effort lock and the log warns.
- The `auto` and `never` modes can over-share (see Permissions).

The decisions and their reasons are recorded in ADR 0126 (the store) and ADR 0127 (the pipeline) in the product repository.
