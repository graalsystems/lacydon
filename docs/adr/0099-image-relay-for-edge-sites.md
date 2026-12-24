# ADR 0099 — Image relay for edge sites: `/v2/` of the API host, public project only, reads by digest

**Date**: 2026-10-28 · **Status**: accepted (Vincent, 2026-10-30; in service on dev and in prod since 2026-10-28) · **Scope**:
`deploy/graal/templates/edge-registry{,-configmap}.yaml`, `_app-vs.tpl` (route `/v2/`), `values*.yaml` (`edge.registry`),
the CI's image mirrors (replaced on 2026-11-08 by the derived image `runtime-images/edge-registry`: brotli-libs fixed, CVE-2026-111497, no upstream tag fixed), `edge.install.sh.ftl` (`detect_registry_mirror`, `write_registries`),
the operator's infrastructure (`fqdnEgress` `relay-images-edge`) · **Completes**:
[ADR 0085](0085-event-driven-edge-mqtt.md)

## Context

ADR 0085 promises a site that only needs HTTPS egress to the API. The proof through the PUBLIC ingress
(2026-10-27, `dev/devices/edge-bench/e6-public.sh`, handoff `edge-e6.md`) showed that this was false for
images: `registry.example.com` has no public DNS record (it only resolves through the operator's VPN). A site
outside our network pulls neither the agent (`graal-runtime/edge-agent`) nor the runtimes of its runs
(`graal-runtime/python`…). The previous proofs went through the VPN and could not see it; the public
proof only succeeded with preloaded images.

All the images a site needs are in the Harbor project `graal-runtime`, **public** by decision
(tenant enrollment at the operator's: "nothing confidential and nothing that belongs to a user").

## Options

| # | Option | Verdict |
|---|---|---|
| 1 | Expose Harbor on the Internet | Rejected: Harbor serves the whole platform (all tenants); we would expose its login, API and administration for a single use, and sites would see the operator's name in their references |
| 2 | **Read-only relay under the API host** | **Retained** |
| 3 | Public mirror (ghcr, Docker Hub) | Rejected: copy and re-signing at each version, publication at a non-sovereign third party |
| 4 | Signed offline bundle | Kept for disconnected sites (v1.3 defense, ADR 0085 §9); does not replace the online path |

Rejected variant of option 2: a relay **authenticated per device**. Enrollment is done by the agent, in
its pod: the first pull (the agent image) happens BEFORE the site has an identity. And the project is
public: authentication would protect nothing confidential.

## Decision

1. **An nginx** (`graal-edge-registry`, copy by digest of `nginxinc/nginx-unprivileged:1.29-alpine`, the console's
   base) relays Harbor under `/v2/` of the API host, and **only**:
   - `GET|HEAD /v2/`: Harbor's challenge, **realm rewritten** to `https://<host>/v2/_token` (service and scope kept);
   - `GET /v2/_token`: Harbor's **anonymous** token, for `repository:graal-runtime/<repository>:pull` only
     (scope encoded or not, exact case); the client's `Authorization` header is removed;
   - `GET|HEAD /v2/graal-runtime/<repository>/(manifests|blobs)/sha256:<64 hex>`: **by digest only**, relayed
     through the NORMALIZED path (`$uri`, the one the filter validated); only a `Bearer` passes (never a Basic),
     never a cookie, no `Set-Cookie` returned.
   Everything else: 404 (tags, catalog, other projects, uploads) or 403 (methods). Caps per client
   address (`X-Real-IP`) AND global (connections, rate per connection), nothing buffered or written to disk,
   no Secret, no state. Realm written with the platform host; the `/v2/` route is never served on
   a tenant's custom domain.
2. **On the site side, nothing changes in references**: `install.sh` detects the relay (401 on `/v2/` with a
   realm of the SAME origin) and writes `/etc/rancher/k3s/registries.yaml` (mirror `registry.example.com` →
   the API origin), before the first start of k3s, or with a restart if k3s was already there. A
   `registries.yaml` of the site is never rewritten (warning). `--no-registry-mirror` and `--uninstall`
   remove the file written by graal (and only that one). The
   digests, the agent's `allowed_registries` policy and pinning remain as today.
3. **Signature**: through the relay, `cosign` does not reach the registry (and the relay does not serve signature
   tags); for an image from THIS registry, the digest, which came from the API over HTTPS, is authoritative —
   as on a box without cosign. An `--image` from another registry is still verified by cosign.
4. **Network**: the pod's egress to Harbor is a `fqdnEgress` of the host platform (`app: graal-edge-registry`,
   443) — dev first, prod after the proof.

## Consequences

- **Prod**: armed only after the off-network proof on dev; the global caps protect Harbor and
  the public ingress, a cache remains the answer if pull traffic grows.
- A first runtime pull sends its layers (up to ~1 GiB each) through the public ingress and the
  relay: acceptable for a few sites; a cache (registry in proxy mode) will come if traffic requires it.
- Anyone can pull `graal-runtime` by digest from the Internet. That is the already decided property of this
  project (public in Harbor); the relay does not widen what is readable, it makes it reachable.
- References remain `registry.example.com/...` on the site (visible with `kubectl`). A `graal.systems`
  registry name is a separate change (references, signature, agent policy).

## Evidence

| # | Evidence | Result |
|---|---|---|
| 0 | Independent security review of the diff (2026-10-28) | 0 blockers; 3 major (Basic relayed, raw path passed on, no global cap) and 6 minor: all fixed before merge |
| 1 | nginx from the image, configuration rendered by the chart, against the real Harbor (2026-10-28) | 25/25: `..` and `%2F` traversals refused, Basic never relayed, uppercase scope refused, no `Set-Cookie`; ping 401 + rewritten realm, anonymous token (encoded scope), manifest and largest layer by digest (digests verified), HEAD; refusal of tags, catalog, another project, a token of another project or with write access, POST/PUT; no token in the log |
| 2 | `install.sh`: detection and writing (`EdgeInstallScriptTest`) | relay detected → file written; replayed → unchanged; site's file → not modified; 404, realm of another host, `--no-registry-mirror` → nothing; `--no-registry-mirror` removes graal's file, never the site's |
| 3 | Off-network site (host of another project, isolated systemd container, public DNS, without proxy or preloaded image), against dev, 2026-10-28 | dev's install.sh (graal-api 243ac616): relay detected, `registries.yaml` written before k3s; Harbor **unresolvable** from the site; agent image pulled through the relay, pod started (enrollment refused: dummy code, expected); python runtime (264 MB) pulled through the relay in 27 s; `:latest` refused (NotFound); 42 requests from the site's public address in the relay log. Site torn down, host returned to its initial state |
| 4 | Public throughput of the relay (28 MB layer, from the off-network host) | 14 to 17 MB/s (HTTP/1.1 and HTTP/2). A first attempt at ~70 KB/s did not reproduce: **unexplained** (cold Harbor/RGW read assumed, not verified) |
| 5 | **Prod, off-network site, without preloaded image** (graal-api fad75fc9, relay at 30 s), 2026-10-28 | 4/4: installation and going online in 82 s; python run `complete` in 187 s (runtime pull through the relay included), logs read back; 443 cut (`raw` table, proven from the agent pod): offline in 110 s, run kept queued (`published`), delivered on return, `complete` in 17 s; revocation: link cut in 1 s, reconnection refused at 5 s. Project, job, enrollment deleted, device revoked, console session revoked, host returned to its initial state |
| 6 | Prod, first pass | FAILURE: a Harbor → relay stream stuck at 5.2 MB out of 25 until the 300 s timeout, agent pull failed; timeout brought down to 30 s (#428) |
| 7 | **Cause of the stuck stream** (2026-10-28) | nginx resolved Harbor only once; egress is a Cilium `toFQDNs` rule (DNS TTL 60 s, `tofqdns-idle-connection-grace-period: 0s`): the IP was no longer allowed once the entry expired, both new AND established connections cut. Measured: 36/36 failures from the dev pod, 0/36 from a workstation; a resolution done in the pod reopened the path at once. Fix: cluster `resolver`, `server … resolve` every 10 s |
| 8 | After the fix (#431), 2026-10-28 | dev, relay pod, after 10 min of inactivity: 0 failures out of 36 transfers (36/36 before); Cilium FQDN cache renewed on its own (expiry pushed back without traffic); prod, through the public ingress from the off-network host, after 10 min of inactivity: 0 failures out of 24 |
| 9 | Periodic failures in prod (2026-10-29/30) | 15 min at one request per second: 21 failures out of 541, one every ~42 s, each blocked for 10 s; dev: 0. Upstream log (#460): `uct=0.000` (reused connection), no header. In prod, Harbor resolves to 172.16.3.2 (dev: <ip-internal>, `coredns-custom` rule absent from prod) and on this path a persistent connection dies silently after ~40 s. Fix #461: `keepalive_time 20s`, `keepalive_timeout 10s`. After: **0 failures out of 692**, worst 397 ms |
| 10 | Full off-network pass against prod after #431 and #461 (2026-10-30) | 4/4: going online in 53 s; python run `complete` in 33 s (187 to 253 s before: runtime pull through the relay now fast); outage: offline in 86 s, run kept (`published`) then delivered, `complete` in 6 s; revocation 1 s / 5 s. A previous pass had frozen: the bench's cut (`raw` table, port read before address translation) also dropped pod → local apiserver; it now excludes 10.42.0.0/15 |
| 11 | **Site behind a corporate proxy**, against prod (2026-10-30) | `e6.sh`: site without route, only way out a squid (CONNECT 443, allow list WITHOUT Harbor, public addresses); install.sh detects the relay through the proxy; agent and python runtime pulled through squid then the relay (relay log: 12 edge-agent requests, 14 python; no tunnel to Harbor); checks 0 to 9 green (installation 226 s, python run 42 s, cancellation, 120 s outage with queued run, continuous service, revocation, broker isolation). A first pass had failed: squid reached the INTERNAL address of the ingress (172.16.1.2, VPN DNS, hence through the workstation's tunnel), then degraded (26 to 335 KB/s; 0.69 MB/s measured from WSL at the same moment). **Transient**: re-measured afterwards over 6 rounds, the internal ingress and Harbor give the same throughput over the VPN (6 to 7 MB/s, tunnel ceiling; public IP through the home router: ~20 MB/s), from WSL as from Docker Desktop. `E6_RESOLVE_PUBLIC=1` remains the right bench setting: a customer site goes through the public address |
