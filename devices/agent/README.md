# graal device enrollment agent

A *device* is an appliance that runs its own k3s, reached by the platform through a
WireGuard tunnel, with Akri for its USB peripherals. graal launches runs on it as on an
infrastructure. Decision, threats and requirements: [ADR 0027](../../docs/adr/0027-devices-work-again-public-bounded-signed-enrollment.md).

| File | Role |
|---|---|
| `graal-device-agent.sh` | the agent, POSIX sh (dash, busybox, bash). `run` = enrolls if needed, renews the kubeconfig token, sets the target again |
| `graal-device-agent.service` | the systemd unit (oneshot at startup, retries every 30 s on failure) |
| `graal-device-agent.timer` | daily rerun: the kubeconfig token lasts 30 days and `run` renews it |
| `device-agent.env.example` | template of `/etc/graal/device-agent.env` (no secret) |
| `k3s/graal-device-rbac.yaml` | what the device's k3s must carry: `graal-run` under PSA restricted, SA `graal-runner`, SA `graal/graal-api` + Role `graal-scheduler` bounded to `graal-run`. **Never cluster-admin** |

Ported from `team/client/itx/usb/2-startup-script/2-register.sh` (legacy), without its Loki/MinIO
credentials, without `set -x` or `curl -vvv`, without the bootstrap token bound to `cluster-admin`, and with the
v2 signature: the legacy signature (over `"<id>\n"`, replayable) is refused by graal-api.

## The cycle

1. **Platform**: a user creates an enrollment (console, Administration › Devices, or
   `POST /api/v1/enrollments`). The response carries `device_certificate`: a base64 PKCS#12
   (alias `device`, empty password), valid for 7 days (`graal.devices.enrollment.ttl`), **single
   use**. It is an enrollment permission: it is transported like a secret.
2. **Device**: `base64 -d > /etc/graal/device.p12`, then the agent:
   - `POST /api/v1/devices` (public route, body ≤ 64 KiB) with that PKCS#12;
   - stores the private key, returned **only once**, in `/var/lib/graal-device/device.key` (0600);
   - builds the kubeconfig of the SA `graal/graal-api` (30-day token, renewed every day by the timer; server = WireGuard address **as a literal IP** — a host name is refused — which must be in the platform's `graal.devices.allowed-apiserver-cidrs`);
   - **signed** `PATCH /api/v1/devices/{id}`: name, `target` (`kubeconfig` mode), instance types.
3. **Platform**: a run with `device_id` goes to the device's cluster.

## Signed request (`GRAAL-DEVICE-V2` format)

```
Authorization: GRAAL-HMAC-SHA256 <base64(ECDSA-P256-SHA256(string))>
X-Tenant: <tenant>             X-Graal-Date: <Unix seconds>
X-Graal-Nonce: <16-128 [A-Za-z0-9_-]>   X-Graal-Content-SHA256: <sha256 hex of the body>   (PATCH)

string = "GRAAL-DEVICE-V2\n<METHOD>\n<path>\n<X-Tenant>\n<date>\n<nonce>\n<sha256 of the body>"
```

±5 min window (NTP clock mandatory), single-use nonce. `GRAAL_API` is an **origin**
without a path: the signed path must be the one graal-api receives (`/api/v1/devices/<id>`).

## Installing on an appliance

```bash
# on the device, as root; prerequisites: k3s, wg-quick@wg0 active, curl openssl jq
k3s kubectl apply -f k3s/graal-device-rbac.yaml
install -m 0755 graal-device-agent.sh /usr/local/bin/graal-device-agent.sh
install -m 0644 graal-device-agent.service /etc/systemd/system/graal-device-agent.service
install -d -m 0700 /etc/graal
install -m 0600 device-agent.env.example /etc/graal/device-agent.env   # then edit it: GRAAL_API, GRAAL_DEVICE_APISERVER
printf '%s' "$DEVICE_CERTIFICATE_B64" | base64 -d > /etc/graal/device.p12 && chmod 0600 /etc/graal/device.p12
install -m 0644 graal-device-agent.timer /etc/systemd/system/graal-device-agent.timer
systemctl daemon-reload && systemctl enable --now graal-device-agent.service graal-device-agent.timer
journalctl -u graal-device-agent.service -n 20      # "device enrolled: <id>" then "target set"
/usr/local/bin/graal-device-agent.sh status          # signed GET: 200 and the device record
```

## Trying without an appliance

`dev/devices/simulate.sh [http://localhost:8080]` plays the whole cycle on the local loop, the
k3d cluster standing in for the device (see `dev/CLAUDE.md`).

## Traps

- **OpenSSL 3 and BouncyCastle**: a PKCS#12 exported by `openssl pkcs12 -export` without `-legacy`
  (AES/PBKDF2, empty password) is unreadable by graal-api, and without `-caname device` a
  lone certificate has no alias. Use the PKCS#12 returned by the platform, as is.
- The PEM of the private key arrives on one line: the agent folds it at 64 columns.
- An enrolled device has no owner (it had no token): it is visible to the tenant
  administrators.

## `agent` mode: the Python agent `graal_edge_agent` (ADR 0085)

The default path since [ADR 0085](../../docs/adr/0085-event-driven-edge-mqtt.md): the device
**goes out** over WSS 443 to the platform's MQTT 5 broker, receives **signed** commands,
verifies them, applies its local policy and creates its Jobs in `graal-run` itself. The platform
holds no credential of the k3s. Contract followed to the letter: [`devices/protocol-v1.md`](../protocol-v1.md).
The shell files above serve `kubeconfig` mode (ADR 0027) and do not depend on it.

| Path | Role |
|---|---|
| `graal_edge_agent/keys.py` | P-256 key (0600), CSR, `kid`, signed envelope (§3), broker token (§5) |
| `graal_edge_agent/enroll.py` | `POST /api/v1/edge/enroll` (code + CSR), identity, platform keyring (`GET /api/v1/edge/keys`) |
| `graal_edge_agent/mqtt.py` | MQTT 5 link (WSS, `clean_start=false`, 7 d session, QoS 1, signed Will, renewed token, `CONNECT` proxy) |
| `graal_edge_agent/commands.py` | `run` / `cancel` / `desired`: signature, addressing, `not_after`, idempotence `id` + `run_id`, `generation` |
| `graal_edge_agent/policy.py` | `/etc/graal/policy.yaml`: registries, types, caps; **absent = nothing is allowed** |
| `graal_edge_agent/k8s.py` | `EdgeRunSpec` → ConfigMap (`/graal` RO) + Job or Deployment/Service + NetworkPolicy, PSA restricted |
| `graal_edge_agent/tracker.py`, `logship.py` | `run` statuses, logs in batches (`seq`, 10,000 lines, gzip+base64 > 4 KiB), `GRAAL_RUN_RESULTS`, cleanup |
| `graal_edge_agent/store.py` | SQLite on a PVC: send queue (ack/run > presence > log), seen ids, runs, `generation_applied` |
| `Dockerfile.edge-agent` | non-root image (10001), no shell, `ARG BASE` base pinned by digest (harbor) |
| `k8s/` | `graal-edge` + `graal-run` (PSA restricted), SA + Role bounded to `graal-run`, configuration, policy, PVC, Deployment — shipped as is by `install.sh` |

### Installing a site: one command (lot E4)

```bash
curl -fsSL https://<api>/api/v1/edge/install.sh | sudo sh -s -- --code XXXX-XXXX --name atelier-lyon-1
```

The code comes from the console (Devices › Add an edge site; 24 h, single use). The script,
served by graal-api from `backend/app/src/main/resources/templates/edge.install.sh.ftl`, is POSIX
sh (dash, busybox), runs as root, is replayable, and displays no secret. The agent runs **in a pod
of the local k3s**, never on the host; nothing is installed with pip.

| Step | What it does | Explicit failure |
|---|---|---|
| a. checks | Linux amd64/arm64, root, HTTPS egress to the API (`/api/v1/edge/keys`, proxy included), clock (warns beyond 120 s of drift from the API's `Date` header), disk (3 GiB minimum, warns under 10) | DNS, PROXY, TLS, NETWORK, edge mode off (501) |
| b. k3s | absent: **v1.36.5+k3s1**, official binary and `install.sh` verified by pinned sha256; proxy copied into `k3s.service.env`; traefik removed. Present: reused (proxy added to its environment if missing) | wrong checksum, k3s not ready |
| c. manifests | `graal-edge` and `graal-run` under PSA restricted, SA + Role bounded to `graal-run`, PVC, Deployment, image **by digest** (cosign v3 verified if present on the host) | image not found, refused (private project), no variant for the architecture |
| d. configuration | ConfigMap `graal-edge-agent-config` (`edge-agent.yaml`, `mqtt-url`, `ca.pem`); code in the Secret `graal-edge-enroll` via `--from-file` from a 0600 file (never in `ps`); proxy **with credentials** in the Secret `graal-edge-proxy` | — |
| e. policy | ConfigMap `graal-edge-policy`, set **once**: `registry.example.com/graal-runtime/` by digest, 2 CPU, 4 GiB, 24 h per run | — |
| f. waiting | pod started (300 s), then `graal-edge-agent status` in the pod until enrollment and connection to the broker (120 s) → `site online: <device_id>`; the code Secret is then erased | CODE REFUSED, TLS, PROXY, DNS, NETWORK, BROKER |

| Option | Effect |
|---|---|
| `--code XXXX-XXXX` | enrollment code; optional when replaying on an already enrolled site |
| `--name <name>` | name of the site in the console (`device_name`) |
| `--image <ref>@sha256:<digest>` | the customer's mirror; default: the image graal-api publishes (`graal.edge.agent-image`) |
| `--ca-file <pem>` | corporate CA: curl checks and the agent's `ca_file`. If the proxy also intercepts TLS to the registry, add it to the host store so that k3s can pull the images |
| `--proxy http://[u:password@]host:port` | default: `HTTPS_PROXY`, which `sudo` erases — prefer the option |
| `--k3s-airgap <archive.tar>` | site without internet: `k3s` (or `k3s-arm64`), `install.sh` and `k3s-airgap-images-<arch>.tar.zst` from release v1.36.5+k3s1 (checksums verified); `edge-agent*.tar` (OCI archive of the image) optional |
| `--uninstall` | deletes `graal-edge` and `graal-run` (runs, device key); **k3s stays** |

Replaying the same command repairs: configuration rewritten (a checksum in the Deployment restarts the
pod if it changes), policy kept, pod restarted as long as the site is not enrolled. The k3s
pins are at the top of the template; the CI drift check refuses a difference between the manifests embedded by the script and those of `k8s/`.

**Image.** `registry.example.com/graal-runtime/edge-agent:<sha>`, built by the Trigger
`graal-edge-agent-trigger` (push of `devices/agent/**` on `main`), scanned (Trivy, blocking on
CRITICAL) and signed (cosign, `deploy/cosign.pub`). **Public** project: a site's k3s has no
Harbor credential (a private project returns `pull access denied` there). A single architecture (amd64)
as long as the CI does not do multi-arch.

### Installing by hand (without install.sh)

```bash
export GRAAL_API_URL=https://api.graal.systems
envsubst < k8s/config.yaml > /tmp/config.yaml && cp /tmp/config.yaml k8s/config.yaml
# k8s/kustomization.yaml: replace the dummy digest with that of the built image
k3s kubectl apply -k k8s/
printf '%s' XXXX-XXXX > /root/code && chmod 0600 /root/code
k3s kubectl -n graal-edge create secret generic graal-edge-enroll --from-file=code=/root/code && rm /root/code
k3s kubectl -n graal-edge rollout restart deploy/graal-edge-agent
k3s kubectl -n graal-edge exec deploy/graal-edge-agent -- graal-edge-agent status   # "enrolled: true"
k3s kubectl -n graal-edge logs deploy/graal-edge-agent | grep -m1 'connected to the broker'
k3s kubectl -n graal-edge delete secret graal-edge-enroll                              # code consumed
```

Without a Secret, `graal-edge-agent enroll --code …` through `kubectl exec` works too. As long as it is
not enrolled, `run` waits (or enrolls on its own if `GRAAL_EDGE_ENROLL_CODE` is set, which the
Secret does). Corporate proxy: `proxy:` in `edge-agent.yaml` (or `GRAAL_EDGE_PROXY`), `NO_PROXY`
honored; corporate CA: `ca_file:`.

### Developing

```bash
cd devices/agent && uv sync && uv run pytest && uv run ruff check . && uv run ruff format --check .
uv run graal-edge-agent --config ./edge-agent.yaml status      # offline, no secret displayed
docker build -f Dockerfile.edge-agent -t graal-edge-agent:dev .
```

The tests need neither a cluster nor a broker (fake k3s, fake paho client, fake local proxy).

### Traps

- **RabbitMQ caps the MQTT session at 86,400 s** (`mqtt.max_session_expiry_interval_seconds`,
  measured on 4.3.6: CONNACK returns `SessionExpiryInterval: 86400` for 604,800 requested). The chart
  (lot E3) must set `604800`, otherwise an outage of more than a day loses the pending commands.
  The agent logs a WARN when the broker returns less than 7 d.
- RabbitMQ **closes the connection** on a publication refused by the topic ACL: the agent only publishes
  on `…/<t>/<d>/evt`, but a refusal on the hook side shows up as a reconnection loop.
- `paho-mqtt` is pinned to **exactly 2.1.0**: `GraalMqttClient` replaces an internal method
  for the `CONNECT` tunnel (`tests/test_mqtt.py::test_paho_version_guard`).
- Losing the PVC `graal-edge-state` = losing the key: re-enroll with a new code.
