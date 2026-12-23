# E0 — edge broker: RabbitMQ 4.3.6 is suitable (GO)

Measured on 2026-10-19 by `dev/devices/edge-bench/bench.sh`. It can be replayed from scratch: `bench.sh`
sets up, measures and tears down in about 25 min, and returns 0 if everything is green. The last three
full runs are green; the last one ran with the exact code of this folder. The contract tested is that of
[`devices/protocol-v1.md`](../../../devices/protocol-v1.md); the decision is [ADR 0085](../../../docs/adr/0085-event-driven-edge-mqtt.md).

## The bench

- **Device**: k3d `edge-e0-device` (k3s v1.31.14) on an `--internal` docker network, with no published
  port. The Python pods (paho-mqtt 2.1.0, MQTT 5, WebSocket, TLS verified against the bench CA)
  are under PSA `restricted`. Their only way out is squid, which only allows
  `CONNECT broker.edge.graal.internal:443`.
- **Broker**: `rabbitmq:4.3.6@sha256:3e5cc232…`, with the `rabbitmq.conf` and `enabled_plugins` of this
  folder: WSS 443 on `/mqtt`, AMQP 5672, neither 1883 nor plaintext WebSocket.
- **Auth**: `authsrv.py` (standard library only, hand-written ECDSA P-256) plays
  graal-api's `/internal/edge/broker/{user,vhost,resource,topic}`. It verifies the §5 token, requires
  `client_id = graal-<d>` and only grants read `graal.v1.<t>.<d>.cmd` and write `…evt`. The
  `graal-api` AMQP account is internal to the broker: `internal` comes before `cache → http`.
- **Platform**: `plat.py` (pika 1.4.4) publishes signed commands on `amq.topic`, with
  `expiration`. It consumes the quorum queue `graal.edge.events` (`graal.v1.*.*.evt.#`).

## Result (full run of 2026-10-19, all GREEN, code 0)

| # | Check | Measurement |
|---|---|---|
| 0 | Isolated site | broker unreachable directly; squid: `CONNECT broker:443` → 200, `broker:5672` → 403, `1.1.1.1:443` → 403 |
| 1 | MQTT 5 WSS connection through squid | valid token accepted. Refused with CONNACK 0x86: wrong signature, expired token, `exp` beyond 3600 s, another device's token, another device's `client_id`, anonymous, unknown device |
| 2 | ACL | only `subscribe …/<d>/cmd` and `publish …/<d>/evt` get through. Refusals (B's cmd, B's evt, `#`, `+/cmd`, `<d>/#`, `<d>/evt` for reading, `<d>/cmd` for writing, `evt/run`) end with a **DISCONNECT 0x80**, not with a SUBACK/PUBACK 0x87. A Will set on `…/B/evt` is accepted at CONNECT, but refused at publication (topic write deny): nothing arrives |
| 3 | evt → AMQP, cmd → device | QoS 1 evt received in the **quorum** queue; AMQP cmd delivered to the device in 7 ms, QoS 1. Both signatures are verified |
| 4a | Will, kill -9 of the agent | signed `presence online:false` in the AMQP queue **3.1 s** after the kill. All of this delay comes from squid: the tunnel closes 3.1 s after the client dies; RabbitMQ publishes the Will less than 20 ms after seeing the closure |
| 4b | Will, network cut (packets dropped) | **135 s** with a 60 s keep alive. Log: `keepalive timeout in Web MQTT connection`. The delay depends on the time of the last PINGREQ: count between 1.5 and 2.5 × the keep alive |
| 5 | Persistent session | `session_present=true`; 3 commands published offline, received in order, without duplicates; at the next reconnection, 0 messages |
| 6 | Expiration | a command with `expiration=3000` placed between two at 120 s is not delivered after 10 s offline. **The device does NOT see a *Message Expiry Interval*** (property absent), even for those that are delivered |
| 7 | 600 s outage | 3 commands published at +150, +300 and +450 s, delivered in order and only once. The last one arrives 10 s after the link is back (paho reconnection, 15 s cap between two attempts), with `session_present=true`, then `presence online:true` |
| 7a | Inactivity, token expiry | 0 disconnections in 150 s with a 60 s keep alive, and 0 with 90 s. The 90 s control has a 60 s token, expired 90 s earlier: the token is only verified at CONNECT |
| 8 | Load (`docker stats`, average of 5 readings) | idle: 140 to 153 MiB, 1 to 4% of one core. With 20 devices connected (20 WSS, 20 session queues): 152 to 165 MiB, less than 1%. About **0.6 MiB per connected device**, as an order of magnitude |

## What RabbitMQ does exactly (and what the protocol must take from it)

- **Expiration**: the AMQP 0.9.1 `expiration` property is a per-message TTL, applied by the broker.
  The expired message is never delivered, even if it is stuck behind a longer-lived message. On the
  other hand, it **is not translated** into an MQTT 5 *Message Expiry Interval* towards the device. It is
  `not_after`, in the signed payload, that is authoritative on the agent side: the sentence "Also set as MQTT
  message expiry interval" of §4.1 holds on the broker side only.
- **What the broker actually asks the HTTP backend** (in addition to the topics of §5):
  `resource exchange amq.topic read|write` and
  `resource queue mqtt-subscription-graal-<d>qos1 configure|read|write`. `client_id` arrives on
  `user`, `vhost` and `resource`, and as `variable_map.client_id` on `topic`. **Binding `client_id` to
  `<d>` is mandatory**: without that binding, a device takes over another one's session and reads its queued
  commands. `user` is called twice per connection. An authentication refusal costs the client about 3 s.
- **Token**: it is only verified at CONNECT. An open connection outlives its `exp` (measured in
  7a; no MQTT 5 re-authentication in RabbitMQ). Revoking a device therefore amounts to closing its
  connection on the broker side (to be planned in E1), and the agent must remake its token at each reconnection.
- **Sessions**: classic queue `mqtt-subscription-graal-<d>qos1`, `x-expires` = 604800000. The default
  cap of `mqtt.max_session_expiry_interval_seconds` is **86400 (1 d)**: it must be raised
  to 604800. These queues are not replicated (`mqtt.durable_queue_type = quorum` exists, to be set
  from the first day of a cluster).
- **Not used by the protocol, hence without effect**: QoS 2 (disconnection 0x9B), shared
  subscriptions (absent), retained messages (per node).

## Traps

- `web_mqtt` cuts an idle WebSocket after ~60 s. With a 90 s MQTT keep alive, the
  connection drops every ~65 s (measured); at 60 s, the margin is only a few seconds.
  Hence `web_mqtt.ws_opts.idle_timeout = 180000`.
- `rabbitmqctl -q` reading stdin (`add_user` without a password, `import_definitions`) never
  returns. Definitions are imported without `-q`, and the import is asynchronous.
- A `docker exec` as root before the first startup creates `.erlang.cookie` as root, and the server
  dies with `eacces`. Always use `docker exec -u rabbitmq`.
- `list_connections` and `list_mqtt_connections` do not show web_mqtt connections. The count
  comes from `rabbitmq-diagnostics status` ("Connection count").
- ACL refusal = DISCONNECT 0x80. An agent that reconnects in a loop on a forbidden topic must
  realize it: it is a configuration error, not a network failure.
- paho 2.x: pass `clean_start=False` explicitly. Renew the token **and** the Will in
  `on_pre_connect`, otherwise the reconnection after 1 h presents an expired token.
- Bench: k3s refuses an `--internal` network without a default route (on-link route set by a
  `k3d-entrypoint`). `ubuntu/squid` exits with 1 without a message with `access_log stdio:/dev/stdout`.
  The workstation's `date` (uutils) ignores `%3N`. gitleaks takes
  `auth_http.topic_path = http://host:8000/…` for a key: we keep URLs without a port.
- No `docker build` (the workstation's "heavy" lock often waits behind several `verify` runs):
  the Python image is a `pip install` in a disposable container, followed by a `docker commit`. Its
  versions are those of `py.Dockerfile`.

## Not verified

RabbitMQ cluster (a single node here) and failover of a node; going through the real NGINX Ingress (the
bench terminates TLS in RabbitMQ); real 4G link (latency, MTU); more than 20 devices; revocation of an
open connection; publication of commands over AMQP 1.0 (whose TTL might be translated into
*Message Expiry Interval*); Mosquitto (unnecessary: GO).

## Files

`bench.sh` (bench), `authsrv.py` (HTTP auth, stdlib), `device.py` and `edgelib.py` (device side),
`plat.py` (platform side), `rabbitmq.conf` and `enabled_plugins` (minimal configuration retained),
`squid.conf`, `py.Dockerfile`. The bench secrets (CA and TLS key, P-256 keys of the platform and
of the 26 devices, AMQP password) are generated in `E0_WORK` (0700, deleted by `down`) and are
passed on no command line.

---

# `e2e.sh` — LOCAL end-to-end proof of the edge (before E6)

The E0 bench above exercises the **broker** with simulated actors. `e2e.sh` exercises the **product**:
the real graal-api (the repository's jar), the broker configured **by the chart rendering**, and the real agent
(`devices/agent`, image built from `Dockerfile.edge-agent`) on an isolated k3s whose only way out
is squid. Everything goes through the real REST API, with a Keycloak user token (`platform-admin`).

```sh
E2E_JAR=backend/app/target/graal-api.jar dev/devices/edge-bench/e2e.sh          # all: down → up → test → down, code 0 if everything is GREEN
dev/devices/edge-bench/e2e.sh up | test | down                                    # by step; `all --keep` does not tear down
```

Variables: `E2E_JAR` (copied into `E2E_WORK` at `up`), `E2E_WORK` (default `~/.cache/graal-edge-e2e/work`,
0700, generated secrets, deleted by `down`), `E2E_NOT_AFTER` (default `PT2M`, set in
`GRAAL_EDGE_RUN_NOT_AFTER` for check 5b), `E2E_CUT_S` (outage, default 60 s),
`E2E_BYPASS_DLX=1` (widens the AMQP permissions for a jar older than the fix of P; default 0), `E2E_AGENT_BUILD=docker` (real `docker build`, under the heavy lock).
Duration: `up` ≈ 8 min, `test` ≈ 35 min.

## The setup (names `edge-e2e-*`, nothing shared)

| Part | What runs |
|---|---|
| Platform (network `edge-e2e-plat`) | PostgreSQL, Keycloak, SeaweedFS: images and init of `dev/compose.yaml` (`dev/postgres/init`, `dev/keycloak/admin-realm.json`, `dev/seaweedfs`). Free host ports chosen at `up` (127.0.0.1 only). |
| graal-api | the jar on `eclipse-temurin:25-jre` (digest of `backend/Dockerfile`), uid 10001, read-only rootfs. Environment = **ConfigMap rendered by `helm template deploy/graal`** (edge armed, `hookPort: 8082`) + local URLs (like `dev/api-image.sh`). Alias `graal-api-svc.graal.svc`, the name the chart writes into the broker config. Signing key generated, passed with `-e` (environment of the docker client, never as an argument). |
| Broker | `rabbitmq:4.3.6` (digest of the E0 bench), `/etc/rabbitmq` = **the files of the rendered `edge-configmap.yaml`**; the `render-definitions.sh` init container is replayed as is. Alias `graal-edge-svc.graal.svc`. |
| Ingress | nginx 1.28 (Docker Hub proxy of harbor), TLS under the name `app.edge-e2e.internal` (disposable CA): `/internal` 404, `= /mqtt` → web_mqtt 15675 (WebSocket, unbuffered, 3600 s), `/` → API with `X-Real-IP` — what `_app-vs.tpl` does. |
| Site (network `edge-e2e-site`, `--internal`) | k3d `edge-e2e-device` (k3s v1.31.14, no published port, local-path kept for the PVC), preloaded images (agent, run image, local-path, busybox). Squid: only way out, `CONNECT app.edge-e2e.internal:443` only. |
| Agent | manifests of `devices/agent/k8s` applied like `install.sh` (namespaces, RBAC, PVC, policy, ConfigMap `edge-agent.yaml` + `ca.pem` + `mqtt-url`, Secret `graal-edge-enroll` from a file, Deployment with the local image). Default policy **unchanged** (`registry.example.com/graal-runtime/`, `require_digest: true`). |
| Seed | `dev/seed/seed.py --tenant graal-admin --without-env --without-data --steps tenant,project` (trial mode: platform tenant, `platform-admin`, `previsions` project), `GRAAL_DEV_ENV` and `--data-dir` inside `E2E_WORK`: `dev/.env` is neither read nor written. |

## The checks

| # | Check |
|---|---|
| P | graal-api declares and consumes `graal.edge.events` with the AMQP permissions **rendered by the chart** |
| 0 | isolated site: no port, Ingress unreachable directly, squid only lets `CONNECT app:443` through |
| 1 | `POST /enrollments` → `code` + `install_command`; the agent enrolls on its own (`POST /edge/enroll` through squid); device `online`, `mode: agent`, name and location from the enrollment, host name in `properties.hostname` |
| 2 | `GET /edge/keys`: signature verified (openssl), list applied by the agent (`platform-keys.json` format 2) |
| 3 | `python` job (mode `module`) with `device_id`: `delivery` accepted, `complete`, logs read back, `GRAAL_RUN_RESULTS` sent up |
| 4 | cancellation of a long run: `killed`, Job removed from the site |
| 5a / 5b | squid stopped: run launched during the outage delivered and `complete` on return; expired run → `failed` `RUN_EXPIRED`, never launched |
| 6a / 6b / 6c | continuous docker service: keeps running during the outage; stop (`killed`) → removed by the desired state; job deletion → removed |
| 7a / 7b / 7c | second device (real code + CSR) refused on the first one's topic; command signed by another key, published on `amq.topic` with graal-api's AMQP account, rejected by the agent; `/internal/edge/broker/user` 404 on 8080 and through the Ingress, served on 8082 |
| 8 | `spark` → 400 `DEVICE_JOB_TYPE_UNSUPPORTED`; job with an identity → 400 `DEVICE_IDENTITY_UNSUPPORTED` |

## Traps (measured while setting up this bench)

- **An image imported into k3s has no `@sha256:` reference** (`crictl … repoDigests: []`) and importing
  a `docker save` archive regenerates the manifest (digest ≠ the harbor one). The agent's policy
  requires a digest: the bench reads the digest back from `ctr images ls` and sets the reference (`ctr images tag`),
  which is what a pull by digest does on a real site. `GRAAL_RUNTIME_IMAGE_PYTHON` receives that reference.
- **`kubectl apply` of the namespaces loses the race for the `default` SA** (AlreadyExists): three attempts, like
  `apply_quoted` in `install.sh`.
- **Broker token ≤ 300 s**: `edgelib.make_token` passed 900 s (accepted by `authsrv.py`, refused by
  graal-api: "token expired or valid for more than 300 s"). Default brought down to 240 s.
- **The agent's masking of enrollment codes eats UUID segments** (`[A-Z2-9]{4}-[A-Z2-9]{4}`:
  `47c9ad43-[code masked]-9a43-…`). A search by full id in the agent's log fails.
- `curl --data-urlencode "password@file"` also sends the trailing newline.
- No `docker build` by default (the heavy lock had eleven `verify` runs queued on 2026-10-19): the steps
  of `Dockerfile.edge-agent` are replayed in a disposable container then `docker commit`, like the Python
  image of the E0 bench.
- `POST /tenants/{id}/storage` returns 500 on this jar (`NoSuchMethodError okio.Okio.socket`: `okhttp-jvm 5.3.2`
  and `okio 3.6.0` in `BOOT-INF/lib`, also on the `graal-api:cat-engines` and `hadoop-demo` images):
  no file library is possible, python jobs go through `module` (`python3 -m timeit -n 1 -r 1 …`).

## Result (full `all` run of 2026-10-21, jar from the 10:44 verify, exit 0: 16 GREEN)

| # | Result | Measurement |
|---|---|---|
| P | GREEN | `graal.edge.events` quorum, 2 consumers, with the AMQP permissions rendered by the chart |
| 0, 1, 2 | GREEN | isolated site; device online in 45 s, `mode: agent`, name and location from the enrollment; key list verified and applied |
| 3 | GREEN | python run `complete` in 15 s, `delivery: accepted`, log read back, results `{"ok":1}` |
| 4, 5a, 5b | GREEN | `killed` + Job removed in 3 s; run queued during a 60 s outage → `complete` 6 s after the return; expired run → `failed` `RUN_EXPIRED` in 182 s, never launched |
| 6a, 6b, 6c | GREEN | docker service: same pod, 0 restarts, 11 "tick" during the outage; kill → Deployment removed in 3 s; `DELETE /jobs/{id}` → removed in 3 s |
| 7a, 7b, 7c, 8 | GREEN | B does not read A's topic; forged command → `UNKNOWN_KID`, no Job; hook 404 on 8080 and through the Ingress, `deny` on 8082; explicit 400 refusals |

graal-api log: 0 ERROR lines; agent: 0 ERROR.

The run of 2026-10-19 (exit 1) had found four defects, fixed since: dead-lettering through the default
exchange refused by the chart permissions (P), `read_namespaced_pod_log` returned as `"b'…'"` by
kubernetes 36 (3), NPE on the run of a service on a device (6b), service never removed when the
job was deleted (6c). Outside the edge: okhttp 5 brought in by the OTLP exporter broke `POST
/tenants/{id}/storage` (branch `fix/otel-without-okhttp5`).

Teardown verified: 0 containers, 0 clusters, 0 `edge-e2e*` networks, `E2E_WORK` deleted.

## `e6.sh` — the E6 proof AGAINST DEV (VM behind squid)

`dev/devices/edge-bench/e6.sh up|install|test|down|all` (bash). An ubuntu 24.04 + systemd "VM" on
an `--internal` docker network (default route to a firewall that drops everything), a squid as the only
way out (CONNECT 443 to an allowlist: the dev API, Harbor, GitHub for k3s, Docker Hub for its
system images); `install` pastes the installation command served by dev (`https_proxy` +
`--proxy`), `test` plays a python run, a cancellation, a continuous service and an outage of `E6_CUT_S` seconds
(default 7200) with a run launched during it, then deletes what it created on dev. Result and defects
found: `docs/handoff/edge-e6.md` § E6 proof.

Traps of this workstation (Docker Desktop under WSL): bridge containers resolve no name and the dev
host is an address on the operator's VPN — squid receives the addresses of its allowlist through `--add-host`; images
go through `crane` (the daemon reaches neither Docker Hub nor Harbor reliably); the proxy is given to the
pods by its IP. Variables: `E6_USER` (a tenant administrator: `admin-demo` on `energie-demo`),
`E6_BYPASS_NO_PROXY=1` (only for an `install.sh` older than #233).
