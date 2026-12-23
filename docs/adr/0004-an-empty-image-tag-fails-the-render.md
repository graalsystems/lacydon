# ADR 0004 — An empty image tag makes the rendering fail

**Date**: 2026-09-24 · **Status**: accepted · **Scope**: `deploy/graal`

## Context

No graal image is built yet: the tenant's CI is not
armed. Yet the charts must be ready, reviewed and verified.

Ophélie's chart leaves `tag: ""` in `values.yaml` and seeds it in
`values-dev.yaml` — because Argo CD Image Updater writes there a `parameter
override` that is authoritative. graal has no Image Updater (P6): a `tag: ""`
would stay empty.

Three possible outcomes for an empty tag:

| Outcome | What you see |
|---|---|
| `image: …/graal-api:` | refusal at apply, cryptic apiserver message |
| `image: …/graal-api` (without tag) | Kubernetes resolves `:latest` — what is running becomes undeterminable |
| failure at **rendering** | message written by us, before ArgoCD touches anything at all |

## Decision

The `graal.image` helper passes the tag through `required`, with a message that says what to
do: *"this is the SHA of the commit built by Tekton (CI namespace).
Paste it into values-<env>.yaml"*.

## Consequences

- As long as the tags are empty, the `graal-app-dev` Application is in **rendering**
  error, visible in ArgoCD with this message. That is the correct state: dev cannot
  come up without an image, and it is better to say so than to let people guess.
- `deploy/check-charts.sh` sets a fake tag (`--set-string`, forty zeros)
  to be able to verify the charts without images. These `--set` will disappear the day
  `values-dev.yaml` carries real SHAs.
- `helm lint` **without** these `--set` fails on a misleading YAML syntax
  error: `required` cuts the rendering in the middle of a document. This is the
  intended behavior, not a chart defect — hence the comment in the script.
