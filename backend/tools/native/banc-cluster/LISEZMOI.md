# Banc du binaire natif DANS un cluster k3d (ADR 0107, « Banc élargi »)

Ce que graal-api joint par le DNS d'un Service (noyaux, endpoints, entrepôts gérés, MLflow) ne se prouve pas avec un
binaire sur l'hôte. Ici : le binaire en Deployment dans le namespace `graal` d'un cluster JETABLE, sous le compte de
service `graal/graal-api`, à côté d'un MLflow et d'un relais vers le Keycloak de la pile à soi.

1. Image (jamais poussée) : `native/graal-api` et ses `.so` dans `ctx/native/`, puis
   `docker build -t graal-api:natif-banc ctx` et `k3d image import -c <cluster> graal-api:natif-banc`.
2. Secrets (hors du dépôt) : `graal-api-env` (l'environnement du lanceur, base/Keycloak/S3 vus par
   `host.docker.internal`, émetteur des jetons inchangé, `GRAAL_API_INTERNAL_URL` sur le Service,
   `GRAAL_ICEBERG_RUN_TOKEN_KEY`, `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, images épinglées par digest) et
   `graal-mlflow-env` (base et bucket de MLflow) : `kubectl -n graal create secret generic … --from-env-file=…`.
3. `kubectl apply -f socle.yaml` ; preuves : `dev/smoke/mlflow-k3d.py`, `notebook-session-k3d.py`, `serving-k3d.py`
   (`K3D_CONTEXT=k3d-<cluster>`) et `entrepot-gere.py` (namespace client à soi, Role `graal-scheduler` + statefulsets
   et persistentvolumeclaims, infrastructure `private` créée par l'administrateur de la plateforme : fiable).

Détail, pièges et résultats : `docs/handoff/chantier-natif-reprise.md` §4 (« Banc élargi »).
