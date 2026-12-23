# Edge protocol v1 — platform ↔ device (MQTT 5)

Contract shared by graal-api (`backend/app`, package `graal.systems.system.edge`) and the agent
(`devices/agent/graal_edge_agent`). Decision: [ADR 0085](../docs/adr/0085-event-driven-edge-mqtt.md).
Every change is **additive**: an unknown field is ignored, an unknown `kind` is acknowledged
`rejected` with the reason `UNKNOWN_KIND`.

## 1. Transport

- **MQTT 5** over **WSS 443** (`wss://<API host>/mqtt`), TLS verified by the host store (corporate
  CA can be added). MQTTS 8883 possible, not required.
- Default broker: RabbitMQ 4 (plugins `rabbitmq_mqtt`, `rabbitmq_web_mqtt`). The protocol
  uses **only** standard MQTT 5: a customer's broker is suitable. No retained message, no
  shared subscription.
- Device client: `client_id = graal-<device_id>`, `clean_start = false`, *session expiry
  interval* 604800 s (7 d), QoS 1 everywhere, *keep alive* 60 s.
- Platform side (RabbitMQ broker): graal-api speaks **AMQP 0.9.1** to the `amq.topic` exchange. The
  MQTT plugin translates the topics there: `/` becomes `.` in the routing key
  (`graal/v1/t/d/evt/run` ↔ `graal.v1.t.d.evt.run`). Events arrive in the quorum queue
  `graal.edge.events` (binding `graal.v1.*.*.evt.#`), consumed by all replicas.

## 2. Topics

`<t>` = tenant identifier, `<d>` = device identifier.

| Topic | Direction | Content |
|---|---|---|
| `graal/v1/<t>/<d>/cmd` | platform → device | signed command: `run`, `cancel`, `desired` |
| `graal/v1/<t>/<d>/evt` | device → platform | signed event: `presence`, `run`, `log`, `ack` |

The device is only allowed to **subscribe** to `…/<t>/<d>/cmd` and to **publish** on
`…/<t>/<d>/evt` (per-topic authorization, §5). A single topic per direction: the order of a
device's messages is preserved.

## 3. Signed envelope (both directions)

```json
{ "payload": "<base64 of the JSON bytes of the message>", "sig": "<base64 DER ECDSA P-256/SHA-256 over these bytes>", "kid": "<key fingerprint>" }
```

- What is signed is **the bytes** transmitted: no JSON canonicalization.
- `kid` = first 16 hex characters of the SHA-256 of the public key (SubjectPublicKeyInfo DER).
- Commands: signed by the **platform key** (`GRAAL_EDGE_SIGNING_KEY`). Its public key is
  returned at enrollment (`platform_public_key`): it is the device's **trust anchor**. Any later
  key goes through the **endorsed** list of `GET /api/v1/edge/keys` (§3.1).
- Events: signed by the **device key** (generated on the box, CSR at enrollment, ADR 0085
  §Security; the public key is in the database, as in ADR 0027).
- An envelope whose signature, `kid`, `tenant` or `device` do not match is
  **ignored** on the platform side (WARN log, counter) and acknowledged `rejected` on the device side.

### 3.1 Platform keys: anchor, endorsement, revocation

TLS is not enough to authenticate a key: a corporate proxy that decrypts it (the case provided for
by `ca_file`), or that is compromised, sees HTTPS and WSS. If it could add its key to the device's
keyring, it would sign `run` commands executed in `graal-run`. Hence three rules, applied by the agent:

1. **Anchor (TOFU at enrollment).** The key received in the response of `POST /edge/enroll`
   (`platform_kid`, `platform_public_key`) is the only one accepted on the strength of the channel, under the
   protection of the single-use code. A new enrollment starts again from its new anchor.
2. **Endorsement.** `GET /api/v1/edge/keys` returns a **§3 envelope** whose message is of
   `kind: "keys"` and contains the **complete** list of keys. The agent only applies it if it is
   signed by an **already trusted and still valid** key. Otherwise (unsigned list, invalid
   signature, unknown signer, `kind` other than `keys`, a single wrong entry, empty list, no
   key still valid): nothing is added or removed, WARN log, and the command that triggered the
   reread is acknowledged `rejected` `UNKNOWN_KID`.
3. **The list is the reference.** A verified list **replaces** the keyring: an absent `kid` is
   removed, the anchor included (revocation). A list whose `at` is older than the last one
   applied is refused (replay of an authentic but stale list), unless its content is the
   same (replicas with skewed clocks).

Signed message (in `payload`, JSON bytes signed as they are):

```json
{
  "v": 1,
  "id": "0b6f4c1e-8a57-4c39-9d0e-2f1a7b3c5d9e",
  "kind": "keys",
  "at": 1800000000000,
  "body": {
    "keys": [
      {"kid": "9f2c1d7a4b8e6f03", "public_key_pem": "-----BEGIN PUBLIC KEY-----\n…\n-----END PUBLIC KEY-----\n"},
      {"kid": "3a7e5b9c1d2f4086", "public_key_pem": "-----BEGIN PUBLIC KEY-----\n…\n-----END PUBLIC KEY-----\n", "not_after": 1800086400}
    ]
  }
}
```

| Field | Rule |
|---|---|
| `v`, `id`, `kind` | `1`, a UUID, `"keys"` |
| `at` | integer, Unix ms, **signing time**; serves as anti-replay (monotonic on the platform side) |
| `tenant`, `device` | **absent**: the list holds for the whole platform (ignored if present) |
| `body.keys` | 1 to 16 entries `{kid, public_key_pem (PEM SPKI, EC P-256), not_after?}`, `kid` = fingerprint of its key (§3), no duplicate |
| `not_after` | optional, integer, Unix s: beyond it, the key no longer verifies either commands or lists. Do not set it on the key that signs the list |

Envelope returned (the `kid` is that of the list's **signer**, not necessarily the first one listed):

```json
{"payload": "<base64 of the message above>", "sig": "<base64 DER ECDSA P-256/SHA-256>", "kid": "3a7e5b9c1d2f4086"}
```

Device side: reread at most every 5 min on an unknown `kid`, and **every hour** in
any case (it is what carries revocation). The state is stored in `platform-keys.json`
(0600, atomic write, bound to the `device_id` and to the enrollment anchor:
`{format: 2, device_id, anchor_kid, at, keys}`). A file with wider permissions, from another
enrollment or in the old format (unendorsed list) is ignored: back to the anchor, WARN log.

**Rotation** (key A → key B):

1. graal-api signs commands with B and publishes `{B, A}` **signed by A** (A stays listed as long as
   it signs unexpired commands, 24 h). A device that only knows A learns B.
2. Removal of A: graal-api publishes `{B}`. Signed by A, it is learned even by a device that
   missed step 1; signed by B, only by those that saw step 1. Keep the private key
   of A to sign the list for at least a device's maximum absence time (7 d of session + 1 h).
3. **Leak of A**: publish `{B}` signed by A right away. A device switches at its next
   reread (≤ 1 h). Limit: whoever holds A can also sign a list; as long as the device
   has not applied `{B}`, the intruder who is on the path can race it. A device whose
   anchor is lost or compromised **re-enrolls** (new code).

## 4. Messages

Common fields of the message (in `payload`):

| Field | Type | Rule |
|---|---|---|
| `v` | integer | `1` |
| `id` | UUID | unique; idempotency key (the receiver ignores an `id` already seen) |
| `kind` | string | see below |
| `tenant`, `device` | strings | must be those of the topic |
| `at` | integer, Unix ms | sender's timestamp |
| `body` | object | specific to the `kind` |

### 4.1 Commands (platform → device)

| `kind` | Specific fields | Rule |
|---|---|---|
| `run` | `not_after` (Unix s), `body = {run_id, job_id, project_id, spec: EdgeRunSpec}` | Past `not_after`, the device does not launch: `ack` `expired`. Broker side, the platform also sets `expiration` (AMQP): an expired command is never delivered. The device does **not** see a *message expiry interval* (RabbitMQ 4.3.6, E0 bench): only the signed `not_after` is authoritative for it. An already known `run_id` → `ack` `duplicate`, without a rerun |
| `cancel` | `body = {run_id}` | Stops the run's Job or Deployment; `run` `killed` event |
| `desired` | `generation` (increasing integer), `body = {services: [EdgeRunSpec + run_id]}` | **Complete** state of the desired continuous services. The device converges (creates, updates, deletes) and ignores a `generation` ≤ the one already applied. Sent by the platform on every change **and** in response to a `presence` whose `generation_applied` is behind |

`EdgeRunSpec` (v1):

```json
{
  "type": "python | docker | bash | notebook",
  "mode": "batch | service",
  "image": "harbor.example/graal/runtime-python@sha256:…",
  "command": ["/bin/sh", "/graal/run.sh"],
  "env": {"KEY": "value"},
  "files": [{"path": "run.sh", "mode": "0755", "content_b64": "…"}],
  "resources": {"cpu": "500m", "memory": "512Mi"},
  "ports": [{"name": "http", "port": 8080}],
  "timeout_s": 3600
}
```

`files` is mounted read-only in `/graal`. No Secret: in v1, no identity goes to
a device (ADR 0085). The agent applies the PSA `restricted` template itself (non-root, drop ALL, seccomp
`RuntimeDefault`, read-only root, `/tmp` as `emptyDir`), a ServiceAccount without a token and a
NetworkPolicy that refuses ingress. It **refuses** (`ack` `rejected`) a spec that falls outside its local
policy (`/etc/graal/policy.yaml`: allowed registries, CPU/memory caps, allowed types).

### 4.2 Events (device → platform)

| `kind` | `body` | Effect on the platform side |
|---|---|---|
| `presence` | `{online, agent_version, k3s_version, capacity: {cpu, memory}, generation_applied}` | `Device.online`, `last_seen`, `agent_version`; sends `desired` again if `generation_applied` is behind. The MQTT **Will** is a `presence` `online:false` signed at connection |
| `ack` | `{message_id, outcome: accepted \| rejected \| duplicate \| expired, reason?}` | Delivery state of the command (`device_message.state`); `rejected` or `expired` on a `run` → run `failed` with the reason (`RUN_REJECTED`, `RUN_EXPIRED`) |
| `run` | `{run_id, status: running \| complete \| failed \| killed, reason?, exit_code?, results?}` | Run status, with the same effects as `RunEventWatcher` (`GRAAL_RUN_RESULTS` results, artifacts, notifications, triggers). **A terminal status is not rewritten** |
| `log` | `{run_id, seq, lines: [{t, s, l}]}` or `{run_id, seq, enc: "gzip+base64", data}` | Appended to `s_system.device_run_log`, capped per run; read back by `GET /jobs/{id}/runs/{id}/logs`. `seq` increasing per run, duplicates ignored |

The statuses are those of graal (`RunEventWatcher`, `JobManager.TERMINAL`): the console has nothing to
learn.

## 5. Authentication and authorization at the broker

- MQTT user name: `<d>`. Password: short token signed by the device key:
  `GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>`, with `sig` = ECDSA P-256/SHA-256 of
  `GRAAL-EDGE-MQTT-V1\n<t>\n<d>\n<exp>\n<nonce>`. `exp` ≤ now + 300 s; nonce of 16 to 64
  `[A-Za-z0-9_-]`.
- The broker delegates to graal-api (`rabbitmq_auth_backend_http`, behind `cache`) on an
  **internal** route, refused by the Ingress: `/internal/edge/broker/{user,vhost,resource,topic}`. graal-api
  verifies the token against the device's public key. It only grants `read` on the key
  `graal.v1.<t>.<d>.cmd` and `write` on `graal.v1.<t>.<d>.evt`. Everything else is refused: another
  device, another tenant, `#`, an exchange other than `amq.topic`.
- The broker also asks (measured on the E0 bench): `resource exchange amq.topic read|write` and
  `resource queue mqtt-subscription-graal-<d>qos1 configure|read|write` (and the Will queue
  `mqtt-will-graal-<d>`). `client_id` arrives on `user`, `vhost`, `resource` and as
  `variable_map.client_id` on `topic`: it **must** equal `graal-<d>` everywhere, otherwise a device
  takes over another one's session. An ACL refusal cuts the connection (DISCONNECT 0x80) — for a topic
  that the connection has not yet used (see Revocation).
- Token lifetime: 300 s at most (security review). It is only verified at CONNECT.
- **Revocation** (debt 61, 2026-10-23). RabbitMQ's MQTT plugin does not ask the hook again for a topic
  permission already granted on the connection: a deleted device kept its own and still published
  its presence (measured on dev: 186 s without a cut, no call to the hook). When a device is
  deleted, graal-api:
  1. withdraws its pending commands (`withdrawn`, `DEVICE_REVOKED`) and empties its desired state;
  2. fails its open runs (`failed`, reason `DEVICE_REVOKED`);
  3. **cuts its connection** by deleting its MQTT session queues (`mqtt-subscription-graal-<d>qos1`,
     `qos0`, `mqtt-will-graal-<d>`) through its own AMQP account, without a tag: `configure` on those names
     only (measured on 4.3.6: Web MQTT connection cut in 0.01 s; another name remains refused). The
     commands pending in the session go with it. The cut is replayed after the broker's authentication
     cache (15 s) + 2 s: a reconnection within that window would find a cached `allow`
     decision; afterwards, the hook refuses (unknown device).
  A customer's broker must grant the same `configure` to the platform account; otherwise, the
  open connection of a revoked device holds until the next one.
- The graal-api AMQP account is an internal broker user (credentials in Infisical),
  never delegated.

## 6. Offline

- Commands: kept by the broker's persistent session (7 d). Beyond that, or after `not_after`,
  they are not executed. The desired state is rebuilt on reconnection (`presence` →
  `desired`).
- Events: the agent stores them in a local queue (SQLite on a PVC) and replays them in order.
  The platform is idempotent by `id`. Send priority: `ack` and `run`, then `presence`, then
  `log`. Logs are capped (by default 10,000 lines per run on the device side).

## 7. Enrollment and HTTP routes (additions to the `merged.yaml` contract)

| Route | Access | Body → response |
|---|---|---|
| `POST /api/v1/enrollments` (existing) | `/tenant/admin` | response **extended** with `code` (`XXXX-XXXX`, 8 characters `[A-Z2-9]` without ambiguity, single use, 24 h, stored as a fingerprint) and `install_command`. The PKCS#12 of ADR 0027 is still returned (`kubeconfig` mode) |
| `POST /api/v1/edge/enroll` | **public**, same body and rate bounds as `POST /devices` | `{code, csr (PEM PKCS#10, EC P-256 key), name?, agent_version}` → 201 `{device_id, tenant, platform_kid, platform_public_key (PEM), mqtt: {url, topic_cmd, topic_evt, username}}`. The code is consumed **before** creation (like the 0027 enrollment). Explicit refusals in 400: `ENROLLMENT_REFUSED` (unknown, expired or already used code, CSR unreadable or not P-256) |
| `GET /api/v1/edge/keys` | public | 200: a **signed §3 envelope** `{payload, sig, kid}` whose message is of `kind: "keys"` and carries the complete list `{kid, public_key_pem, not_after?}` (§3.1). Signed by a key the devices already trust (during a rotation: the old one). The agent only reads `payload`, `sig` and `kid`: a plaintext `keys` field may remain at the top level (additive contract), it is ignored |
| `GET /api/v1/edge/install.sh` | public, without secrets | the installation script, parameterized by the API URL |
| `/internal/edge/broker/{user,vhost,resource,topic}` | **internal** (refused by the Ingress, reachable by the broker only) | contract of `rabbitmq_auth_backend_http` (form POST → `allow` / `deny`) |

The device created by `edge/enroll` has `target.mode = "agent"`. The signature of its CSR is verified
(proof of possession), then its public key is stored like that of ADR 0027.
