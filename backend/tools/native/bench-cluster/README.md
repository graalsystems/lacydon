# Test bench for the native binary INSIDE a k3d cluster (ADR 0107, "Extended bench")

What graal-api reaches through the DNS of a Service (kernels, endpoints, managed warehouses, MLflow) cannot be proven with a
binary on the host. Here: the binary as a Deployment in the `graal` namespace of a DISPOSABLE cluster, under the service
account `graal/graal-api`, next to an MLflow and a relay to the Keycloak of your own stack.

1. Image (never pushed): `native/graal-api` and its `.so` files into `ctx/native/`, then
   `docker build -t graal-api:native-bench ctx` and `k3d image import -c <cluster> graal-api:native-bench`.
2. Secrets (outside the repository): `graal-api-env` (the launcher's environment, database/Keycloak/S3 seen through
   `host.docker.internal`, token issuer unchanged, `GRAAL_API_INTERNAL_URL` on the Service,
   `GRAAL_ICEBERG_RUN_TOKEN_KEY`, `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, images pinned by digest) and
   `graal-mlflow-env` (MLflow database and bucket): `kubectl -n graal create secret generic … --from-env-file=…`.
3. `kubectl apply -f foundation.yaml`; proofs: `dev/smoke/mlflow-k3d.py`, `notebook-session-k3d.py`, `serving-k3d.py`
   (`K3D_CONTEXT=k3d-<cluster>`) and `managed-warehouse.py` (your own customer namespace, Role `graal-scheduler` + statefulsets
   and persistentvolumeclaims, `private` infrastructure created by the platform administrator: trusted).

Detail, traps and results: `docs/handoff/chantier-natif-reprise.md` §4 ("Extended bench").
