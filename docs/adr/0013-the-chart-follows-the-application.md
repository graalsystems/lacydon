# ADR 0013 — The chart aligns with the application, not the other way round

**Date**: 2026-09-25 · **Status**: accepted · **Scope**: `deploy/`, `backend/ENV.md`

## The finding

Bringing up the platform for real on k3d, we measured that **the chart and the application did not
speak the same dictionary**:

| Surface | Keys emitted | Keys actually read |
|---|---|---|
| ConfigMap `graal-api-config` | 22 | **4** |
| `preflight` guard (Secret) | 7 | **1** |
| container `env:` | 2 | **0** |

Concrete consequence: the pod connected to PostgreSQL **with an empty password**, targeted
`localhost:5432`, and started anyway. `/actuator/health` answered.

## Why nothing saw it

Neither `helm lint`, nor `kubeconform`, nor admission control could see it: the objects
were **perfectly well formed and perfectly admissible**. And on the application side, the
**43 variables read all have a default** — a `${VAR:default}` whose variable is missing silently takes its
default. So there was, nowhere, either an error or a warning.

The cause: `backend/ENV.md` did not follow the Boot 4 migration of S1/S2. The chart followed it
faithfully; it is the contract that had drifted, not its reader.

## The decision

**The chart aligns with what the application actually reads.**

One file against many, and the application had just started for the first time: reopening its
configuration to make it match outdated documentation would have been the wrong direction.

Three method consequences:

1. **`envFrom: secretRef` is banned from the application container.** It injects the keys **under their
   vault name** and cannot rename — which is precisely why only one of the seven
   watched keys arrived in the right place. The chart now explicitly lists the secrets
   it injects, as named `secretKeyRef`s. More verbose, but the contract becomes visible, and we
   stop pouring some thirty secrets into a process that reads six.
2. **`backend/ENV.md` remains the *Infisical* contract**, that is, the names of the keys **in the
   vault**. It no longer describes the names read by the application. The chart bridges the two.
3. **An empty value is not "no value".** Spring only falls back on `${VAR:default}` if the
   variable is **absent**; a `KEY: ""` **turns off** the feature instead of leaving it at its
   default. The chart therefore sets its keys conditionally rather than emitting them empty.

## What it costs

The chart is more verbose, and it carries knowledge of the application's internals (the names of
its properties). This is accepted: that knowledge already existed, it was simply **wrong and
invisible**.

## What prevents it from drifting again

`deploy/check-env-contract.py`, fourth layer of `deploy/check-charts.sh`, confronts the **rendering**
with the application **source**. It refuses: an emitted key that nobody reads; a key read without
a default and not emitted; a vault key outside the contract; and the return of an `envFrom: secretRef`.
Its detections are proven by fault injection, not merely written.

It is this check, more than the fix itself, that is the deliverable.

## What it would take to change it

That the application starts reading its configuration differently (profiles, `ConfigMap` mounted as a
file, dedicated operator). The bridge would then disappear, but the drift check would remain
useful in another form: the problem it solves is not naming, it is **the absence of a
signal when a configuration configures nothing**.
