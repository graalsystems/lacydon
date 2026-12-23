# ADR 0054 — The YARN bridge: a stock Hadoop client submits to graal, an application becomes a run

**Date**: 2026-10-11 · **Status**: accepted (lot L12 of the "graal complete" program), phases 1 and 2 ·
**Clarifies**: the document `docs/design/yarn-bridge.md` (plan of 27/09, lots 1 to 9) ·
**Links**: [ADR 0018](0018-graal-orchestrates-its-runs-without-crds.md), [ADR 0019](0019-one-networkpolicy-per-run.md),
[ADR 0025](0025-one-secret-per-run-owned-by-its-job.md), [ADR 0030](0030-supply-chain-sbom-blocking-scan-signature-digest.md).

## Context

The legacy code had a "bridge" that imitated a ResourceManager: home-grown RPC, a SASL negotiation that answered
`SUCCESS` unconditionally, one authenticated method out of twelve, a modified client library whose sources
are missing, and no proof that a job ever got to the end (`yarn-bridge.md` §0, §2.6). On the graal side, the bridge type
`yarn` existed in the contract (`POST /bridges`, `GET /bridges/{id}` which returns `configuration`) but returned
files pointing to an RM that did not exist.

The 10/10 brief asks that an `apachehadoop` / `apachemapreduce` / Spark-on-YARN client submit to graal
as to an RM, that containers become run pods (ADR 0018, without CRD, PSA restricted), with as
proof a MapReduce WordCount from a real Hadoop client that ends `SUCCEEDED`.

## Decision

1. **The transport is Hadoop's.** The component `yarn-bridge` (`runtime-images/yarn-bridge`, Java 11,
   Hadoop 3.4.3) stands up Hadoop's `YarnRPC` server for `ApplicationClientProtocol` (port 8032) and
   `HSClientProtocol` (10020, emulated MapReduce history: the client reads the counters there at the end), with the
   protobuf classes of Hadoop itself. An **unmodified** Hadoop 3.x client connects to it with three files
   (`core-site.xml`, `yarn-site.xml`, `mapred-site.xml`) and a token file, all returned by
   `GET /bridges/{id}`. Nothing of the legacy home-grown RPC is reused.

2. **Authentication: SASL `TOKEN` only, never `SIMPLE`.** The token is a Hadoop token of kind
   `RM_DELEGATION_TOKEN` (copy `MR_DELEGATION_TOKEN` for history) whose identifier carries a bridge
   token `gyt1.<payload>.<HMAC-SHA256>` issued by graal-api: tenant, bridge, project, identity, expiry, nonce.
   The SASL password derives from it (`HMAC(key, "pw|" + token)`). The key is `YARN_BRIDGE_TOKEN_KEY` (Infisical,
   ≥ 32 bytes), shared by graal-api and the bridge; rotating it invalidates all issued tokens. A
   connection without a token is refused in every method, with an explicit message (`AccessControlException`).
   The bridge decides nothing on its own: each call is relayed to graal-api (`/yarn/v1/**`, outside the `/api/v1` contract
   like `/iceberg/**`), which re-verifies the token, re-reads the bridge (type `yarn`, same identity, same project) and
   acts **under the bridge's identity**, with its permissions only. Deleting the bridge revokes its tokens.

3. **Naming an identity in a bridge requires being able to use it.** Creating or modifying a `yarn` bridge requires
   `/identity/use` on the named identity (or being it) and `/project/edit` on the named project — otherwise
   `/bridge/create` would be enough to act under any identity of the tenant. The token file is only
   returned to someone who can modify the bridge and use its identity; a reader receives the configuration without a token.

4. **A YARN application = one graal run of the bridge's job, and each YARN container = one pod of that run.**
   At the first submission, graal-api creates in the bridge's project a job `yarn-<bridge>` (type `bash`, image
   `yarn-bridge` resolved like any runtime image, ADR 0016), then one run per application. Two modes,
   chosen by the bridge metadata `mode` (default `graal.yarn.default-mode` = `distributed`):
   - **distributed (`distributed`, phase 2)** — the run's main pod is an **emulated NodeManager** that receives from the
     bridge the ApplicationMaster's launch context and launches it; the stock ApplicationMaster (MRAppMaster,
     Spark's ApplicationMaster) asks the bridge's **emulated scheduler** for its containers
     (`ApplicationMasterProtocol`, port 8030); for **each requested container**, the bridge asks graal-api for one
     more pod (`POST /yarn/v1/applications/{id}/containers`, under the identity of the client's token), which
     graal-api creates as a one-pod Job (`yarn.container.job.yaml.ftl`) **owned by the run's main Job**,
     under the run's NetworkPolicy, PSA restricted, frozen rootfs, S3 credentials and NodeManager token through the
     run Secret. Each pod starts an emulated NodeManager (`NodeManagerShim`) that registers with the bridge
     (HTTP desk, port 8031), serves `ContainerManagementProtocol` (port 8040) and the **MapReduce
     shuffle service** (Hadoop's `ShuffleHandler`, port 13562), localizes resources from S3A and launches the
     command like a NodeManager (`launch_container.sh`, `CONTAINER_ID`, `NM_HOST`, `container_tokens`…); it
     stays alive until the end of the application (reducers read its outputs). No CRD, no new Kubernetes
     permission (the Role already creates Jobs);
   - **local (`local`, phase 1)** — the pod replays `job.xml` and `job.jar` in MapReduce local mode (`LocalReplay`),
     a single pod, like local Spark (D1). Useful for small jobs; MapReduce only.

   The YARN state follows the run: `ACCEPTED` as long as it runs (never `RUNNING`, which would make the client look for the
   ApplicationMaster from outside), `FINISHED/SUCCEEDED`, `FAILED`, `KILLED`;
   `yarn application -kill` kills the run (and its container pods, by their labels). The main pod exits with
   the outcome of the application and publishes in `GRAAL_RUN_RESULTS` the job counters re-read from its history
   (`.jhist`), which the emulated history returns to the client.

5. **The distributed mode tokens derive from the bridge key, per application.** AMRMToken (ApplicationMaster →
   scheduler): the bridge's `amrm` key, which does not leave the bridge; NMTokens and container tokens: key
   `nmkey|<application>`; NodeManager registration: token `nm|<application>`. graal-api does the same
   derivation and puts these last two in the run Secret: a pod of an application only acts on it, and
   a leak is only good for it. The NodeManager environment (token, key) is never passed to
   containers, except the bucket's S3 credentials.

6. **Storage: S3A only.** No HDFS. The run pods receive the keys of the bridge's bucket through the run
   Secret (ADR 0025), under the low-code rules: the bucket carries the project label and the identity has `/bucket/read`
   and `/bucket/edit` on it. The client writes its staging and its inputs with **the same keys**, which
   `GET /bridges/{id}` returns in `configuration["graal-s3.env"]` (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`,
   read by S3A's default credentials chain) — **amendment of 2026-10-23**: without it, an external
   client had no path through graal to the bucket (`GET /secrets/{id}?data` answers 501), and the k3d proof
   went through the seed's administration keys. Same guardrails as the token file (being able to modify the
   bridge and use its identity), plus the low-code rules above: whoever receives the token already acts under
   this identity, which has these keys. Never in an XML (`core-site.xml` is copied into `job.xml`, written into
   the staging and read by the history); no key goes through the bridge itself. Security review of
   2026-10-23: keys returned to a **user** caller only (a client, agent or application token
   remains governed request by request, ADR 0080); each handover leaves a line `AUDIT bridge YARN` (tenant,
   bridge, principal, never the value); a bridge's type can no longer be modified (a PATCH `replace /type`
   bypassed the project check and got the returned configuration stored).

7. **Types: `MAPREDUCE` and `SPARK`.** Spark-on-YARN (`spark-submit --master yarn --deploy-mode cluster`) goes
   through the distributed mode (driver in the ApplicationMaster, one pod per executor). The client's Hadoop user,
   which token RPC does not transmit, is read from the staging path (`…/staging/<user>/.staging/`,
   `…/<user>/.sparkStaging/`). Any other type is refused by an explicit message.

8. **Deployment and network.** The `deploy/graal` chart carries a `yarn-bridge` Deployment (one replica,
   `Recreate`, without SA token, frozen rootfs) and a `ClusterIP` Service (8032, 10020, 8030, 8031), under
   `yarnBridge.enabled`, **at `false` as long as the image has no published digest** (ADR 0030). The run pods
   reach the scheduler and the desk in the platform namespace: the chart adds 8030 and 8031 to
   `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS` (NetworkPolicy of each run) — the tenant's baseline must, for its part,
   let `graal-run` into `graal` on these ports (host platform network policy). Without a key, the bridge
   listens and refuses every call; `/yarn/v1` answers 501 `feature_disabled`.

9. **Exposure outside the cluster, optional.** `yarnBridge.exposure.type` = `NodePort` or `LoadBalancer` adds
   a Service that exposes **the RM and the history only** (the scheduler and the desk stay internal);
   `yarnBridge.exposure.externalAddress` is then the address returned by the configuration files and the
   token service (otherwise the client does not pick its token). At the operator's, `LoadBalancer` is
   refused (quota 0): the path is an **NGINX TransportServer** on a dedicated listener, reached through **the operator's VPN**,
   with the bucket's S3 endpoint reachable from the client workstation — three infra operations (`yarn-bridge.md` §3.6), never a public
   exposure without a written decision from Vincent.

## Limits (stated as they are)

- ~~The application state lives in the bridge's memory~~ — **lifted in the code** (re-read on 2026-10-29): the state of
  distributed applications is persisted by graal-api (`YarnAppStore`, table `s_system.yarn_application_state`,
  changelog `job-updates-l12-yarn-state`); a bridge restart resumes the applications in progress
  (`dev/smoke/sas-yarn/reparti.py`, step 4). Presence in the deployed image (`31fc96ab`, 15/10) **not verified**.
- One pod per container, without reuse; the locality of requests is ignored; at most
  `yarnBridge.maxContainers` containers per application (8 by default).
- PySpark on YARN: the `yarn-bridge` image embeds Python 3.11 and `dev/smoke/sas-yarn/reparti.py` (step 3) launches
  `pi.py` in cluster mode (re-read on 2026-10-29, not replayed); only Hadoop 3.4.3 on the MapReduce client side and Spark 3.5.9
  on the Spark client side are proven — distribution versions (CDP, ODP) fall under lot H12 of
  [ADR 0105](0105-graal-as-the-way-out-of-hadoop.md).
- ~~Container pods are not billed separately (the run is); run quotas only bound the main
  pod.~~ Since [ADR 0105](0105-graal-as-the-way-out-of-hadoop.md) (lot H7, 2026-11-01): each container is
  RESERVED against the tenant's run quota (`runs.cpu.max`, `runs.memory.max`) before its pod is created, under the
  launch lock (`s_system.yarn_container`, `YarnContainerQuotaGuard`), with a cumulative ceiling per application
  (`yarn.containers.max`), and billed at the end of the run (one `INSTANCE` line per container, at the catalog
  instance type that covers it, dimension `source=yarn-container`).

## Consequences

- Replayable proofs, each on a distinct k3d cluster: `dev/smoke/sas-yarn.sh` (local mode: WordCount of a
  stock Hadoop client, run `complete`) and `dev/smoke/yarn-reparti.sh` (distributed mode, bridge IN the cluster exposed
  as NodePort, client OUTSIDE the cluster: WordCount with 2 reduces and SparkPi in cluster mode SUCCEEDED, each
  container turned into a run pod, client without token refused, no SA, Role or RoleBinding created).
- Tests: `YarnBridgeTokensTest`, `YarnBridgeRouterTest` (401 on every route, containers included),
  `BridgeManagerYarnTest`, `DistributedYarnApplicationTest`, `TemplateComplianceTest#yarnContainerPodIsRestricted`,
  `runtime-images/yarn-bridge/smoke.sh`.
- Actions outside the repository: `YARN_BRIDGE_TOKEN_KEY` in Infisical (dev, prod); digest of the `yarn-bridge` image
  published by CI then `yarnBridge.enabled: true`; change to the host platform network policy (ingress `graal-run` → `graal` on
  8030 and 8031); for an external client, TransportServer listener and exposure through the operator's VPN (the S3 keys come
  from `graal-s3.env`, the bucket endpoint must be reachable from the workstation).

- **The keys of `graal-s3.env` are long-lived** (amendment of 2026-10-23). The token expires; the keys do not:
  removing `/bridge/edit`, `/identity/use` or `/bucket/edit` does not revoke those already downloaded, and no
  rotation of a bucket's keys exists today (those of a managed bucket cannot be modified). This is an accepted
  deviation from the rule "a secret read under system authentication does not go out to a user". For a
  declared bucket (`s3`, unmanaged), these are the keys entered by whoever declared it, possibly broader than the
  bucket: to be declared with an S3 user bounded to the bucket. The target is a temporary STS credential, bounded
  to the bucket and to the duration of the token.
- `fs.s3a.endpoint` comes from the bridge metadata `s3_endpoint` (the endpoint as seen from the client workstation), not from that
  of the bucket: an editor of the bridge chooses where the client sends its staging — they already have the keys.

## What would change our mind

- Long applications that must survive a bridge restart: a state store (in the database) for
  the emulated scheduler.
- Many small containers: one pod per container costs a pod startup each; shared NodeManagers
  (several containers per pod) would become preferable.
- A CISO who refuses any Hadoop RPC surface, even internal: the bridge then stays off (`yarnBridge.enabled`)
  and the `hadoop` / `mapreduce` types launched from graal are enough.
