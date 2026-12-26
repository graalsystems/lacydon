# ADR 0142 — The root of the vault may come from elsewhere than the application Secret

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `deploy/graal` (`api.saltKeyFrom`, `api.extraVolumes`,
`api.extraVolumeMounts`, the guard of the pod).

## Context

graal-api reads the root of the tenant vault from the property `graal.secrets.salt-key`, and its previous values from
`GRAAL_SECRETS_PREVIOUS_SALT_KEYS` (ADR 0015, ADR 0039). The chart mounted the first one from the application Secret,
always, and its guard refused to start a pod whose vault lacked it.

An installation may want the root NOT to sit in a Kubernetes Secret: given by a file another agent writes, computed by
an add-on module before the application reads it, or injected in front of the process. Such a property would have been
overridden by the environment variable of the chart, or the pod would have been stopped for a key it must not have.

## Decision

- `api.saltKeyFrom`: `secret` (default, nothing changes) or `external`. Any other value stops the rendering.
- `external`: the chart mounts neither `GRAAL_SECRETS_SALT_KEY` nor `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` in graal-api, and
  its guard requires neither, even when the Secret still holds them. The notes of the release say that something else
  must provide the root.
- `api.extraVolumes` and `api.extraVolumeMounts`: added as they are to the pod and to the `api` container, for whatever
  that something needs to read or write. Settings go through `api.extraEnv`, as before.
- No change in the application: it reads the same property, and refuses to start without it.

## Consequences

- The chart does not check that anything gives the root: with `external` and nothing else, graal-api does not start.
- An existing installation that switches must give the SAME root. Another one opens none of the stored secrets; to change
  it, rotate (ADR 0039), and whatever provides the root provides the previous values too.
- This says nothing of where the root is safe. Once given, it is in the memory of graal-api as before: whoever can run code
  in the pod can read what it protects.

## Rejected

- Leaving `secretEnv` to be overridden: Helm replaces lists, so an operator would copy the whole list to remove one entry
  and miss the next secret a release adds.
- Making the variable optional: a Secret that lost the key by mistake would start a pod that then refuses, later and
  further from the cause; the guard would no longer name it.

## Proof

`deploy/check-charts.sh`, 17th layer: by default the pod is given the variable and the guard requires it; `external`
removes both and keeps the other secrets; a wrong value is refused; the volumes reach the pod; the notes speak.
Removing any one of these from the templates makes it fail. The chart was rendered, not installed on a cluster with
`external`.
