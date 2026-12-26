# ADR 0137 — A project leaves the platform and comes back

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `backend/app` (`system`: `ProjectBundleManager`, the project
inventory, `ProjectArchive`, apply by name for triggers), the console's project settings.

## Context

The definitions of a project (its connections, jobs, workflows and triggers) live only in the database of one
installation. People want to keep them in git, to copy a project, to move it to another installation, and to be able to
leave. Apply by name already writes each object again, but nothing gave them back in a form apply takes.

## Decision

**A project leaves as a zip of one JSON file per definition, and comes back through apply by name.**
`GET /projects/{id}/export` asks `/project/read`; `POST /projects/{id}/imports/project` asks `/project/edit`, before the
body is received. An import is a dry run unless told otherwise, and a write names the digest of the plan that was read:
if the project or the archive changed since, nothing is written.

The property that defines the format: **after an import, a plan of the same archive says `unchanged` for every object,
and the export of the target gives the same files.**

### References

No identifier of the installation is in an archive. An object is written `@{kind:name}` wherever its identifier stood,
also inside a longer string (a script, an environment variable). The replacement is generic: every string of every body
is read, so that a job type added later needs no code here. Text that looks like a reference and was typed by a person is
escaped, and comes back unchanged. An object whose name the caller may not read is written `@{?kind:number}`: neither its
identifier nor its name leaves, and the import refuses to guess it.

At import a reference is found by name, with the rights of the importer: first in the archive, then in the target. An
absent object and one the importer may not read give the same answer. Two objects of the same name are ambiguous and
nothing is chosen for them.

### Secrets

The fields that hold a secret value are removed at export, counted, and refused at import: the password of a git
repository or of a library, typed credentials, notification headers, keys and connection strings, the signing secret of a
webhook trigger. A reference to a secret of the platform stays, as a name. On an update the target keeps its own values:
the password of a git repository for the address it was given for, even if the archive names another user of it. It goes
nowhere new, and nobody would see it missing before the next run.

The registry credentials that an old docker job row may still hold are removed too, and are not carried into an update:
the platform refuses them on such a job.

A password typed in clear in a script, an argument, an environment variable, a setting of the job (`conf`), the address,
the parameters, a header or the body of an HTTP step is text like any other: **it leaves as it was typed**. Of the
headers of an HTTP step, only `authorization`, `cookie` and `host` are refused when it is written; `X-Api-Key`, for one,
is accepted. The URL of a notification leaves as it is too, with the token some services put in it: the platform already
shows it to whoever may read the job. The export says all this before it downloads.

### Schedules

A copy must not run jobs twice by surprise. Unless `start_schedules=true`, a created job or workflow is written without
its time schedule (it runs once, when asked), an updated one keeps the schedule it has in the target, and a new
`object_created` trigger is written disabled. A `run_completed` or `webhook` trigger starts nothing by itself and is
written as it is.

### What is left out

The archive holds definitions, not what they produced nor what a person must give again. Each of these is counted in the
manifest under `left_out`:

| Left out | Why |
|---|---|
| runs, workflow runs, sessions, previews | history of what happened here |
| secret values, Kerberos identities | to be given again where the project goes; an archive is a file people copy |
| managed connections, data stores, endpoints, workspaces | resources the platform created and runs, not definitions; a connection to one is cited by name |
| experiments and their runs | results |
| system jobs | the platform's own |
| objects the caller may not read, without a name, or sharing a name | a reference by name would be a guess |

Buckets, warehouses, streams, infrastructures, devices, identities, secrets, libraries, users and groups belong to the
tenant: they are cited by name and listed under `requires`.

### What is received

An archive is hostile until proved otherwise. It is bounded before it is read (size of the body) and while it is read
(number of files, size of each, total once inflated, depth of the JSON, number of references), in memory; nothing is
written to disk. Unknown paths, two files of one name, duplicate JSON keys, a file not named after what it holds, a name
longer than the platform keeps, the platform's own fields (id, project, owner, dates, `managed`) and a field or a type
this version does not know are refused by name. The settings are under `graal.project.import.*`.

## Consequences

- An import is not one transaction: it writes object by object and stops at the first refusal, saying what was written.
  Running it again finishes the work, because apply by name is idempotent.
- The digest of the plan is checked once, before the first write. A change made in the target while the objects are being
  written is not seen.
- A caller who disconnects in the middle stops the import where it is. The next plan shows what remains.
- An import is one HTTP request. Writing a thousand jobs took a minute and a half on a busy workstation: a proxy that
  waits less stops it part-way, and running it again finishes it. Writing in the background is the next step if large
  projects need it.
- The type of an existing job, connection or trigger, and the identity of an existing workflow, can not change by an
  import: the plan refuses it rather than keep the old value in silence.
- A webhook trigger gets a new signing secret where it is created: rotate it to read it.
- The code files of a job's libraries are not in the archive: they are cited by file name and must exist in the target.
- The route takes no table of renamings. Someone who moves to other names edits the `@{…}` in the files.
- Add-on modules use the same port (`ProjectBundleInputPort`) to compare two projects.
