# Keeping the keytab in your own cluster: `cluster-secret` Kerberos identity

**Date**: 2026-11-25 · **For**: the operator of a customer's Kubernetes cluster and the tenant administrator ·
**Decision**: [ADR 0114](../adr/0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md), point 4 and clarification
"lot K3" (amends [ADR 0088](../adr/0088-infrastructure-by-kubeconfig-and-namespace.md) §4).

A customer who refuses to entrust a keytab to graal keeps it in a `Secret` of a namespace of THEIR cluster. graal never
reads this Secret, neither through its vault nor through the Kubernetes API: the node's kubelet mounts it in the platform's
`kinit` container, at the startup of each pod of the run. The same route serves for **Hadoop delegation tokens**
obtained by the customer (`hdfs fetchdt`), for an `hdfs` connection only.

This guide describes what was run on the k3d test bench on 2026-11-26 (`dev/smoke/kerberos-k0.sh --steps secret-client,tokens`,
against Samba AD 4.20.6). **Not verified**: a Windows Active Directory, an OpenShift cluster, a cluster outside the workstation
(real network between graal-api and the customer's apiserver).

## 1. On the customer's cluster side (operator)

A dedicated namespace, under PSA `restricted`, that **only** this infrastructure uses (graal refuses a namespace
named by another infrastructure **of the same cluster** — cluster recognized by the fingerprint of its apiserver URL
since 2026-11-26 —, or the platform's runs namespace). The account of the run pods `graal-runner`, without a
mounted token, and an account for the kubeconfig that the tenant administrator will register.

**Put ONLY the keytabs and tokens meant for graal in it, one namespace per trust boundary.** The Role below
READS no Secret, but it does not PROTECT the Secrets of the namespace: whoever can create a Job or a Deployment there (which is the
case of the kubeconfig account, hence of graal-api, and of anyone who obtains that kubeconfig) can write a pod that mounts
any Secret of the namespace. Refusing `get`/`list`/`watch` prevents a read through the API, not a mount. A
keytab of another team, a service account token, a password: in ANOTHER namespace.

The Role below is the platform's (`deploy/install/graal-run-rbac.yaml`) **without `get`, `list` or `watch`
on Secrets**: graal has no need to read a Secret in this namespace. `create` and `delete` remain (a distributed Spark run
creates its authentication Secret there, cleanup deletes it). ⚠️ `delete` on `secrets` has no `resourceNames` (the
names of a run's Secrets are not known in advance): this account can DELETE any Secret of the namespace, the customer's
keytab included — one more reason to put nothing else there, and to keep a copy of the keytab outside the cluster.
Example, to be adapted and applied by the cluster operator — it exists in no graal chart (rule 4 of the
repository: no Role in `deploy/`):

```yaml
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: graal-client
  namespace: team-client
rules:
  - { apiGroups: ["batch"], resources: ["jobs"], verbs: ["get", "list", "watch", "create", "patch", "delete"] }
  - { apiGroups: ["apps"], resources: ["deployments"], verbs: ["get", "list", "watch", "create", "patch", "delete"] }
  - { apiGroups: [""], resources: ["pods"], verbs: ["get", "list", "watch", "delete"] }
  - { apiGroups: [""], resources: ["pods/log"], verbs: ["get"] }
  - { apiGroups: [""], resources: ["serviceaccounts"], resourceNames: ["graal-runner"], verbs: ["get"] }
  - { apiGroups: [""], resources: ["events"], verbs: ["get", "list", "watch"] }
  - { apiGroups: [""], resources: ["services"], verbs: ["get", "list", "watch", "create", "delete"] }
  - { apiGroups: [""], resources: ["configmaps"], verbs: ["get", "list", "watch", "create", "delete"] }
  - { apiGroups: [""], resources: ["secrets"], verbs: ["create", "delete"] }   # no get, no list, no watch
  - { apiGroups: ["networking.k8s.io"], resources: ["networkpolicies"], verbs: ["get", "list", "watch", "create", "delete"] }
  # Cluster under Cilium AND a graal installation that arms `api.runNetworkPolicyCilium` (true on dev and prod of
  # graal.systems, with `runNetworkPolicyDnsRestricted`: then EVERY run receives its CiliumNetworkPolicy, which alone
  # carries its DNS): without this rule, the run's egress policy is not set and the run fails.
  - { apiGroups: ["cilium.io"], resources: ["ciliumnetworkpolicies"], verbs: ["get", "list", "watch", "create", "delete"] }
```

Check: `kubectl auth can-i get secrets -n team-client --as=system:serviceaccount:team-client:<account>` → `no`.

**Cilium** (reread on 2026-11-26 in `RunNetworkPolicies` and `deploy/graal/values-{dev,prod}.yaml`): the setting
`graal.run.network-policy.cilium` is GLOBAL to the graal installation, not specific to an infrastructure. When it is
armed, graal also sets a `CiliumNetworkPolicy` in the customer's namespace (for a run that cites an `http` connection,
and for EVERY run if `dns-restricted` is too, the case of dev and prod): the customer's cluster must then have Cilium (the
CRD `ciliumnetworkpolicies.cilium.io`) and the Role the `ciliumnetworkpolicies` rule above. On an installation where
these settings are false (default, k3d test bench of 2026-11-26), the rule is useless but harmless. **Not verified**: a
`cluster-secret` run on a customer cluster under Cilium with these settings armed; a customer cluster WITHOUT Cilium facing an
installation that arms them (failure expected when setting the policy).

The keytab is set by the customer themselves, without going through graal:

```bash
kubectl -n team-client create secret generic svc-graal-keytab --from-file=svc-graal.keytab=./svc-graal.keytab
```

The volume is mounted in `0440`, owner `root`, group `fsGroup` (10001): the `kinit` container (UID 10002) reads it
through that group — measured on the test bench (`stat`: `440 0 10001`). The Secret name cannot be a name graal creates
(Secret of a run, pull secret, warehouse, KDC or managed store): refused at identity creation.

## 2. On the graal side (tenant administrator)

1. **The infrastructure**: `POST /infrastructures` (type `private`) with the account's kubeconfig and the namespace. Written
   by the tenant administrator, it is **untrusted** (ADR 0088 §4): no platform secret goes there.
   `POST /infrastructures/{id}/check` says it is ready; `get secrets` appears there as refused but **indicative**.
2. **The AD's realm**: `POST /kerberos/realms` (lot K2), KDCs reachable by the runs of this namespace.
3. **The identity**: `POST /projects/{id}/kerberos-identities` with `source: cluster-secret`, `principal`, `realm_id`,
   `infrastructure_id`, `secret_name`, `secret_key`, `content` (`keytab` by default, or `delegation-token`) and, if you
   want it displayed, the `kvno` (DECLARED: graal does not read the keytab). Requires `/project/edit` AND `/infrastructure/edit`
   on the infrastructure.
4. **The connection** designates the identity (`kerberos_identity_id`). A job that cites it runs **only** on this
   infrastructure (elsewhere: 400 `RUN_CONNECTION_INVALID`), without a job identity (a job identity is a secret
   that graal does not send to an untrusted cluster).

What the run receives: volume `krb5-keytab-source` (the Secret, one key, `optional`) mounted **in `kinit` only**, copied
0400 into an in-memory volume from which the `krb5-renew` sidecar renews the ticket; the run container only sees the
cache and the `krb5.conf`. No key in the run Secret (`<key>-run-credentials` is not even created for a job without
another secret). Secret or key missing: the run fails at once, reason `KERBEROS_KEYTAB_SECRET_NOT_FOUND`.

## 3. Delegation tokens (`content: delegation-token`)

The customer obtains the tokens with THEIR ticket (`hdfs fetchdt <file>`) and puts them in a Secret of the namespace. No
`kinit`, no sidecar, no egress to a KDC (a `krb5.conf` of `[libdefaults]` only: the default realm that
the Hadoop client requires, no KDC): the `hadoop-tokens` init container checks that the
key is a Hadoop token file (`HDTS` header) and puts it read-only in each pod that talks to HDFS
(`HADOOP_TOKEN_FILE_LOCATION`). **graal does not renew the tokens**: they live until the namenode's renew-interval
(24 h by default) or their cancellation (`hdfs fetchdt --cancel`), after which the run fails with the Hadoop error
(`token … can't be found in cache`). `hdfs` connections only (another one: 400). Key missing:
`KERBEROS_DELEGATION_TOKEN_NOT_FOUND`; something other than tokens: `KERBEROS_DELEGATION_TOKEN_INVALID`.

**The principal of a token identity is DECLARED, never verified**: graal does not read the tokens, the namenode
attributes them to whoever obtained them (`hdfs fetchdt`), whatever the `principal` written in the identity. The log of
the init container says so ("DECLARED principal …, not verified") and the console displays it as "declared, not verified",
like the kvno of a cluster keytab (security review of #954, minor 4, 2026-11-26).

## Limits, stated as they are

- Whoever has `/infrastructure/edit` on the infrastructure designates any Secret of its namespace (except graal's names);
  the content is only read by a platform container (keytab) or after checking the header (tokens).
- The rule "namespace dedicated to this infrastructure only" has compared the pair (cluster, namespace) since 2026-11-26: the
  cluster is recognized by the fingerprint (`sha256`) of the apiserver URL of the kubeconfig, set at each write of an
  infrastructure. An infrastructure written BEFORE and never rewritten has no fingerprint and counts as being of the same
  cluster (caution: a false positive is an explicit refusal); a write of the infrastructure (PATCH) sets it.
  When the other infrastructure belongs to another tenant, the refusal says neither how many nor which.
- The Role does not protect the namespace's Secrets against a MOUNT (see §1): one namespace per trust boundary.
- Delegation tokens in Flink, Beam and distributed Spark: rendered by the templates, not run on the test bench.
