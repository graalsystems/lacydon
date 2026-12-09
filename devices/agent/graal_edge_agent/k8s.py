# SPDX-License-Identifier: Apache-2.0
"""Rendu d'une ``EdgeRunSpec`` en objets Kubernetes, et accès au k3s local.

Ce que l'agent pose lui-même (protocole §4.1) — la plateforme n'envoie jamais de manifeste :

- une ConfigMap des ``files``, montée en LECTURE SEULE dans ``/graal`` ;
- un Job (``batch``) ou un Deployment + Service (``service``) dans ``graal-run`` ;
- le gabarit PSA ``restricted`` complet : ``runAsNonRoot``, ``runAsUser`` non nul,
  ``allowPrivilegeEscalation: false``, ``capabilities.drop: [ALL]``, ``seccomp RuntimeDefault``,
  racine en lecture seule et ``/tmp`` en ``emptyDir`` ;
- ``automountServiceAccountToken: false`` et un ServiceAccount dédié sans jeton ;
- une NetworkPolicy qui refuse toute entrée (sauf ``service_ingress_cidrs`` de la politique, vide
  par défaut).

Tous les objets portent ``graal.systems/run-id`` : c'est par ce label que l'agent les retrouve,
les suit et les supprime.
"""

from __future__ import annotations

import logging
import threading
from collections.abc import Callable
from typing import Any, Protocol

from .policy import Policy, Resources
from .spec import EdgeRunSpec

log = logging.getLogger("graal_edge_agent.k8s")

LABEL_RUN = "graal.systems/run-id"
LABEL_MANAGED = "graal.systems/managed-by"
LABEL_MODE = "graal.systems/mode"
LABEL_TYPE = "graal.systems/type"
ANNOTATION_DIGEST = "graal.systems/spec-sha256"
MANAGED_BY = "graal-edge-agent"
MANAGED_SELECTOR = f"{LABEL_MANAGED}={MANAGED_BY}"
CONTAINER = "run"
TTL_AFTER_FINISHED_S = 7 * 24 * 3600


def object_name(run_id: str) -> str:
    return f"graal-run-{run_id.lower()}"


def run_selector(run_id: str) -> str:
    return f"{LABEL_RUN}={run_id.lower()}"


def _labels(run_id: str, spec: EdgeRunSpec) -> dict[str, str]:
    return {
        LABEL_RUN: run_id.lower(),
        LABEL_MANAGED: MANAGED_BY,
        LABEL_MODE: spec.mode,
        LABEL_TYPE: spec.type,
        "app.kubernetes.io/part-of": "graal",
    }


def pod_security_context(policy: Policy) -> dict[str, Any]:
    uid = policy.run_as_user
    return {
        "runAsNonRoot": True,
        "runAsUser": uid,
        "runAsGroup": uid,
        "fsGroup": uid,
        "seccompProfile": {"type": "RuntimeDefault"},
    }


def container_security_context(policy: Policy) -> dict[str, Any]:
    # Posé AUSSI au niveau du conteneur : allowPrivilegeEscalation et capabilities ne s'héritent pas.
    return {
        "runAsNonRoot": True,
        "runAsUser": policy.run_as_user,
        "allowPrivilegeEscalation": False,
        "privileged": False,
        "readOnlyRootFilesystem": True,
        "capabilities": {"drop": ["ALL"]},
        "seccompProfile": {"type": "RuntimeDefault"},
    }


def render(
    run_id: str,
    spec: EdgeRunSpec,
    resources: Resources,
    policy: Policy,
    *,
    namespace: str,
    service_account: str,
) -> list[dict[str, Any]]:
    """Les objets du run, dans l'ordre de création (ConfigMap et NetworkPolicy d'abord)."""
    name = object_name(run_id)
    labels = _labels(run_id, spec)
    meta = {
        "name": name,
        "namespace": namespace,
        "labels": dict(labels),
        "annotations": {ANNOTATION_DIGEST: spec.digest},
    }

    config_map = {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {**meta, "name": f"{name}-files"},
        "binaryData": {f"f{i}": f.content_b64 for i, f in enumerate(spec.files)},
        "immutable": False,
    }

    pod_selector = {"matchLabels": {LABEL_RUN: run_id.lower()}}
    ingress: list[dict[str, Any]] = []
    if spec.mode == "service" and spec.ports and policy.service_ingress_cidrs:
        ingress.append(
            {
                "from": [{"ipBlock": {"cidr": c}} for c in policy.service_ingress_cidrs],
                "ports": [{"protocol": "TCP", "port": p.port} for p in spec.ports],
            }
        )
    network_policy = {
        "apiVersion": "networking.k8s.io/v1",
        "kind": "NetworkPolicy",
        "metadata": {**meta, "name": f"{name}-deny-ingress"},
        "spec": {"podSelector": pod_selector, "policyTypes": ["Ingress"], "ingress": ingress},
    }

    env = [{"name": k, "value": v} for k, v in spec.env]
    names = {k for k, _ in spec.env}
    for k, v in (("HOME", "/tmp"), ("TMPDIR", "/tmp")):
        if k not in names:
            env.append({"name": k, "value": v})
    env.append({"name": "GRAAL_EDGE_RUN_ID", "value": run_id.lower()})

    container: dict[str, Any] = {
        "name": CONTAINER,
        "image": spec.image,
        "imagePullPolicy": "IfNotPresent",
        "env": env,
        "resources": {
            "requests": {"cpu": resources.cpu, "memory": resources.memory},
            "limits": {"cpu": resources.cpu, "memory": resources.memory},
        },
        "securityContext": container_security_context(policy),
        "volumeMounts": [
            {"name": "graal-files", "mountPath": "/graal", "readOnly": True},
            {"name": "tmp", "mountPath": "/tmp"},
        ],
        "workingDir": "/tmp",
    }
    if spec.command:
        container["command"] = list(spec.command)
    if spec.ports:
        container["ports"] = [
            {"name": p.name, "containerPort": p.port, "protocol": "TCP"} for p in spec.ports
        ]

    pod_spec: dict[str, Any] = {
        "serviceAccountName": service_account,
        "automountServiceAccountToken": False,
        "enableServiceLinks": False,
        "securityContext": pod_security_context(policy),
        "containers": [container],
        "volumes": [
            {
                "name": "graal-files",
                "configMap": {
                    "name": f"{name}-files",
                    "defaultMode": 0o444,
                    "items": [
                        {"key": f"f{i}", "path": f.path, "mode": f.mode}
                        for i, f in enumerate(spec.files)
                    ],
                },
            },
            {"name": "tmp", "emptyDir": {"sizeLimit": "1Gi"}},
        ],
    }

    objects: list[dict[str, Any]] = [config_map, network_policy]
    if spec.mode == "batch":
        objects.append(
            {
                "apiVersion": "batch/v1",
                "kind": "Job",
                "metadata": dict(meta),
                "spec": {
                    "backoffLimit": 0,
                    "activeDeadlineSeconds": resources.timeout_s,
                    "ttlSecondsAfterFinished": TTL_AFTER_FINISHED_S,
                    "template": {
                        "metadata": {"labels": dict(labels)},
                        "spec": {**pod_spec, "restartPolicy": "Never"},
                    },
                },
            }
        )
    else:
        objects.append(
            {
                "apiVersion": "apps/v1",
                "kind": "Deployment",
                "metadata": dict(meta),
                "spec": {
                    "replicas": 1,
                    "strategy": {"type": "Recreate"},
                    "selector": {"matchLabels": {LABEL_RUN: run_id.lower()}},
                    "template": {
                        "metadata": {
                            "labels": dict(labels),
                            # Un changement de spec redémarre le pod (fichiers de la ConfigMap compris).
                            "annotations": {ANNOTATION_DIGEST: spec.digest},
                        },
                        "spec": {**pod_spec, "restartPolicy": "Always"},
                    },
                },
            }
        )
        if spec.ports:
            objects.append(
                {
                    "apiVersion": "v1",
                    "kind": "Service",
                    "metadata": dict(meta),
                    "spec": {
                        "type": "ClusterIP",
                        "selector": {LABEL_RUN: run_id.lower()},
                        "ports": [
                            {
                                "name": p.name,
                                "port": p.port,
                                "targetPort": p.port,
                                "protocol": "TCP",
                            }
                            for p in spec.ports
                        ],
                    },
                }
            )
    return objects


def runner_service_account(namespace: str, name: str) -> dict[str, Any]:
    return {
        "apiVersion": "v1",
        "kind": "ServiceAccount",
        "metadata": {
            "name": name,
            "namespace": namespace,
            "labels": {LABEL_MANAGED: MANAGED_BY, "app.kubernetes.io/part-of": "graal"},
        },
        "automountServiceAccountToken": False,
    }


# ── accès au cluster ──────────────────────────────────────────────────────────


class Backend(Protocol):
    """Ce dont l'agent a besoin du k3s local. Les objets rendus sont des dict au format de l'API
    (camelCase), comme ``kubectl get -o json``."""

    def ensure(self, obj: dict[str, Any]) -> None: ...
    def apply(self, objects: list[dict[str, Any]]) -> None: ...
    def delete_run(self, run_id: str) -> None: ...
    def list(self, kind: str, selector: str) -> list[dict[str, Any]]: ...
    def read_log(
        self, pod: str, *, since_seconds: int | None = None, tail_lines: int | None = None
    ) -> str: ...
    def version(self) -> str | None: ...
    def watch(self, stop: threading.Event, wake: Callable[[], None]) -> None: ...


class KubeBackend:
    """Le client officiel ``kubernetes``. Délais courts : le k3s est local, un appel lent est une panne."""

    TIMEOUT = (5, 30)

    def __init__(self, namespace: str, kubeconfig: str | None = None):
        from kubernetes import client, config

        if kubeconfig:
            config.load_kube_config(config_file=kubeconfig)
        else:
            config.load_incluster_config()
        self.namespace = namespace
        self.api = client.ApiClient()
        self.core = client.CoreV1Api(self.api)
        self.batch = client.BatchV1Api(self.api)
        self.apps = client.AppsV1Api(self.api)
        self.net = client.NetworkingV1Api(self.api)
        self.versions = client.VersionApi(self.api)
        from kubernetes.client.rest import ApiException

        self.ApiException = ApiException

    def _ops(self, kind: str):
        ns = self.namespace
        c, b, a, n = self.core, self.batch, self.apps, self.net
        table = {
            "ConfigMap": (
                c.create_namespaced_config_map,
                c.read_namespaced_config_map,
                c.replace_namespaced_config_map,
                c.delete_namespaced_config_map,
                c.list_namespaced_config_map,
            ),
            "Service": (
                c.create_namespaced_service,
                c.read_namespaced_service,
                c.replace_namespaced_service,
                c.delete_namespaced_service,
                c.list_namespaced_service,
            ),
            "ServiceAccount": (
                c.create_namespaced_service_account,
                c.read_namespaced_service_account,
                None,
                None,
                None,
            ),
            "NetworkPolicy": (
                n.create_namespaced_network_policy,
                n.read_namespaced_network_policy,
                n.replace_namespaced_network_policy,
                n.delete_namespaced_network_policy,
                n.list_namespaced_network_policy,
            ),
            "Job": (
                b.create_namespaced_job,
                b.read_namespaced_job,
                None,
                b.delete_namespaced_job,
                b.list_namespaced_job,
            ),
            "Deployment": (
                a.create_namespaced_deployment,
                a.read_namespaced_deployment,
                a.replace_namespaced_deployment,
                a.delete_namespaced_deployment,
                a.list_namespaced_deployment,
            ),
            "Pod": (None, None, None, None, c.list_namespaced_pod),
        }
        return ns, table[kind]

    def ensure(self, obj: dict[str, Any]) -> None:
        """Crée l'objet s'il n'existe pas ; ne le modifie jamais."""
        ns, (create, read, *_rest) = self._ops(obj["kind"])
        try:
            read(obj["metadata"]["name"], ns, _request_timeout=self.TIMEOUT)
        except self.ApiException as e:
            if e.status != 404:
                raise
            create(ns, obj, _request_timeout=self.TIMEOUT)

    def apply(self, objects: list[dict[str, Any]]) -> None:
        for obj in objects:
            ns, (create, read, replace, _delete, _list) = self._ops(obj["kind"])
            name = obj["metadata"]["name"]
            try:
                create(ns, obj, _request_timeout=self.TIMEOUT)
                continue
            except self.ApiException as e:
                if e.status != 409:
                    raise
            if replace is None:  # Job : immuable, l'existant est le bon (même run_id)
                continue
            current = self.api.sanitize_for_serialization(
                read(name, ns, _request_timeout=self.TIMEOUT)
            )
            body = {
                **obj,
                "metadata": {
                    **obj["metadata"],
                    "resourceVersion": current["metadata"]["resourceVersion"],
                },
            }
            if obj["kind"] == "Service":
                body["spec"] = {**obj["spec"], "clusterIP": current["spec"].get("clusterIP")}
            replace(name, ns, body, _request_timeout=self.TIMEOUT)

    def delete_run(self, run_id: str) -> None:
        selector = run_selector(run_id)
        for kind in ("Job", "Deployment", "Service", "NetworkPolicy", "ConfigMap"):
            ns, (_c, _r, _rep, delete, list_) = self._ops(kind)
            for item in list_(ns, label_selector=selector, _request_timeout=self.TIMEOUT).items:
                try:
                    delete(
                        item.metadata.name,
                        ns,
                        propagation_policy="Background",
                        _request_timeout=self.TIMEOUT,
                    )
                except self.ApiException as e:
                    if e.status != 404:
                        raise

    def list(self, kind: str, selector: str) -> list[dict[str, Any]]:
        ns, (*_x, list_) = self._ops(kind)
        result = list_(ns, label_selector=selector, _request_timeout=self.TIMEOUT)
        return self.api.sanitize_for_serialization(result).get("items", [])

    def read_log(
        self, pod: str, *, since_seconds: int | None = None, tail_lines: int | None = None
    ) -> str:
        kwargs: dict[str, Any] = {
            "container": CONTAINER,
            "timestamps": True,
            "limit_bytes": 8 * 1024 * 1024,
            "_request_timeout": self.TIMEOUT,
        }
        if since_seconds is not None:
            kwargs["since_seconds"] = max(1, since_seconds)
        if tail_lines is not None:
            kwargs["tail_lines"] = tail_lines
        try:
            # Sans _preload_content=False, kubernetes 36 rend la représentation d'octets (« b'…' ») :
            # aucun log ni résultat ne remontait (preuve e2e du 2026-10-19). On décode nous-mêmes.
            resp = self.core.read_namespaced_pod_log(
                pod, self.namespace, _preload_content=False, **kwargs
            )
            try:
                return resp.data.decode("utf-8", "replace")
            finally:
                resp.release_conn()
        except self.ApiException as e:
            if e.status in (400, 404):  # conteneur pas encore démarré, pod disparu
                return ""
            raise

    def version(self) -> str | None:
        try:
            return self.versions.get_code(_request_timeout=self.TIMEOUT).git_version
        except Exception:
            return None

    def watch(self, stop: threading.Event, wake: Callable[[], None]) -> None:
        """Réveille la boucle à chaque événement de pod géré ; la boucle relit l'état (niveau, pas
        front) : un événement perdu ne coûte qu'un délai de resynchronisation."""
        from kubernetes import watch

        while not stop.is_set():
            w = watch.Watch()
            try:
                for _event in w.stream(
                    self.core.list_namespaced_pod,
                    self.namespace,
                    label_selector=MANAGED_SELECTOR,
                    timeout_seconds=300,
                    _request_timeout=(5, 330),
                ):
                    wake()
                    if stop.is_set():
                        break
            except Exception as e:
                log.debug("watch des pods interrompu", extra={"error": str(e)})
                stop.wait(5)
            finally:
                w.stop()
