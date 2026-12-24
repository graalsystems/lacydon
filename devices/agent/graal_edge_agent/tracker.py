# SPDX-License-Identifier: Apache-2.0
"""Local tracking of the runs: application, statuses, logs, results, cleanup.

Everything is "level based": at every pass, the agent rereads the state of k3s (Jobs, Deployments, Pods
carrying ``graal.systems/managed-by=graal-edge-agent``) and compares it with its database. The pod watch
only wakes the loop: a lost event only costs a delay.

Statuses emitted (``run``): ``running`` (pod started, or service available), ``complete`` / ``failed``
(Job), ``killed`` (cancellation, removal from the desired state). A terminal status is emitted only once.
"""

from __future__ import annotations

import logging
import time
from collections.abc import Callable
from typing import Any

from . import logship
from .config import Config
from .events import Emitter
from .k8s import LABEL_RUN, MANAGED_SELECTOR, Backend, render, runner_service_account
from .policy import Policy, PolicyError
from .protocol import COMPLETE, FAILED, KILLED, RUNNING
from .spec import EdgeRunSpec, SpecError
from .store import Run, Store

log = logging.getLogger("graal_edge_agent.tracker")

# A pod stuck on one of these reasons will never start: the run fails immediately.
FATAL_WAITING = {
    "InvalidImageName",
    "ErrImageNeverPull",
    "CreateContainerConfigError",
    "CreateContainerError",
}
LOST_AFTER_MS = 120_000


def _run_label(obj: dict[str, Any]) -> str | None:
    return ((obj.get("metadata") or {}).get("labels") or {}).get(LABEL_RUN)


def _index(items: list[dict[str, Any]]) -> dict[str, list[dict[str, Any]]]:
    out: dict[str, list[dict[str, Any]]] = {}
    for item in items:
        run_id = _run_label(item)
        if run_id:
            out.setdefault(run_id, []).append(item)
    return out


def _container_status(pod: dict[str, Any]) -> dict[str, Any] | None:
    for status in (pod.get("status") or {}).get("containerStatuses") or []:
        if status.get("name") == "run":
            return status
    return None


def _exit_code(pods: list[dict[str, Any]]) -> int | None:
    for pod in pods:
        terminated = ((_container_status(pod) or {}).get("state") or {}).get("terminated")
        if terminated and terminated.get("exitCode") is not None:
            return int(terminated["exitCode"])
    return None


def _fatal_waiting(pods: list[dict[str, Any]]) -> str | None:
    for pod in pods:
        waiting = ((_container_status(pod) or {}).get("state") or {}).get("waiting") or {}
        if waiting.get("reason") in FATAL_WAITING:
            return f"POD_{waiting['reason'].upper()}: {str(waiting.get('message', ''))[:200]}"
    return None


def _started(pods: list[dict[str, Any]]) -> bool:
    return any(
        (p.get("status") or {}).get("phase") in ("Running", "Succeeded", "Failed") for p in pods
    )


def _job_outcome(job: dict[str, Any]) -> tuple[str, str | None] | None:
    for cond in (job.get("status") or {}).get("conditions") or []:
        if cond.get("status") != "True":
            continue
        if cond.get("type") == "Complete":
            return COMPLETE, None
        if cond.get("type") == "Failed":
            reason = cond.get("reason") or "Failed"
            if reason == "DeadlineExceeded":
                return FAILED, "TIMEOUT: timeout_s exceeded (activeDeadlineSeconds)"
            return FAILED, f"JOB_FAILED: {reason}"
    return None


def _pod_name(pod: dict[str, Any]) -> str:
    return pod["metadata"]["name"]


def _pod_order(pod: dict[str, Any]) -> str:
    return (pod.get("metadata") or {}).get("creationTimestamp") or ""


class Tracker:
    def __init__(
        self,
        *,
        config: Config,
        store: Store,
        backend: Backend,
        emitter: Emitter,
        policy: Callable[[], Policy],
        clock: Callable[[], float] = time.time,
    ):
        self.config, self.store, self.backend = config, store, backend
        self.emitter, self.policy, self.clock = emitter, policy, clock
        self.sa_ready = False

    def now_ms(self) -> int:
        return int(self.clock() * 1000)

    # ── application of the accepted runs ──────────────────────────────────────

    def ensure_base(self) -> None:
        if not self.sa_ready:
            self.backend.ensure(
                runner_service_account(
                    self.config.run_namespace, self.config.runner_service_account
                )
            )
            self.sa_ready = True

    def apply_pending(self) -> None:
        pending = [r for r in self.store.runs(active=True) if r.status == "pending"]
        if not pending:
            return
        self.ensure_base()
        for run in pending:
            self._apply(run)

    def _apply(self, run: Run) -> None:
        now = self.now_ms()
        if run.source == "run" and run.not_after is not None and now / 1000 > run.not_after:
            self._terminal(run, FAILED, reason="RUN_EXPIRED: not_after passed before the launch")
            return
        try:
            spec = EdgeRunSpec.from_dict(run.spec)
            resources = self.policy().check(spec)  # the policy may have changed since the ack
        except (SpecError, PolicyError) as e:
            self._terminal(run, FAILED, reason=f"RUN_REJECTED: {e}")
            return
        objects = render(
            run.run_id,
            spec,
            resources,
            self.policy(),
            namespace=self.config.run_namespace,
            service_account=self.config.runner_service_account,
        )
        try:
            self.backend.apply(objects)
        except Exception as e:  # k3s unavailable: we will retry on the next pass
            log.warning(
                "run objects not created: new attempt",
                extra={"run_id": run.run_id, "error": str(e)[:300]},
            )
            self.store.set_status(run.run_id, "pending", now, error=str(e)[:500])
            return
        self.store.set_status(run.run_id, "applied", now)
        log.info("run objects created", extra={"run_id": run.run_id, "mode": run.mode})

    def _terminal(
        self,
        run: Run,
        status: str,
        *,
        reason: str | None = None,
        exit_code: int | None = None,
        results: dict[str, Any] | None = None,
    ) -> None:
        with self.store.tx():
            current = self.store.get_run(run.run_id)
            if current is None or current.terminal:
                return
            self.store.set_status(run.run_id, status, self.now_ms(), error=reason)
            self.emitter.run(
                run.run_id, status, reason=reason, exit_code=exit_code, results=results
            )
        log.info(
            "run finished",
            extra={
                "run_id": run.run_id,
                "status": status,
                "reason": reason,
                "exit_code": exit_code,
            },
        )

    def _running(self, run: Run) -> None:
        with self.store.tx():
            self.store.set_status(run.run_id, RUNNING, self.now_ms())
            self.emitter.run(run.run_id, RUNNING)

    # ── statuses ───────────────────────────────────────────────────────────────

    def sync(self) -> None:
        active = [r for r in self.store.runs(active=True) if r.status in ("applied", RUNNING)]
        if not active:
            return
        jobs = _index(self.backend.list("Job", MANAGED_SELECTOR))
        deployments = _index(self.backend.list("Deployment", MANAGED_SELECTOR))
        pods = _index(self.backend.list("Pod", MANAGED_SELECTOR))
        now = self.now_ms()
        for run in active:
            run_pods = sorted(pods.get(run.run_id, []), key=_pod_order)
            if run.mode == "batch":
                self._sync_batch(run, (jobs.get(run.run_id) or [None])[0], run_pods, now)
            else:
                self._sync_service(run, (deployments.get(run.run_id) or [None])[0], run_pods)

    def _sync_batch(
        self, run: Run, job: dict[str, Any] | None, pods: list[dict[str, Any]], now: int
    ) -> None:
        if job is None:
            if now - run.updated_ms > LOST_AFTER_MS:
                self._terminal(run, FAILED, reason="JOB_LOST: Job not found in k3s")
            return
        fatal = _fatal_waiting(pods)
        if fatal:
            self.ship_logs_for(run, pods)
            self._terminal(run, FAILED, reason=fatal)
            self._delete(run.run_id)
            return
        outcome = _job_outcome(job)
        if run.status == "applied" and _started(pods):
            self._running(run)  # even if the Job has already finished: running always precedes the terminal status
        if outcome is None:
            return
        status, reason = outcome
        self.ship_logs_for(run, pods)
        results = None
        if pods:
            try:
                tail = self.backend.read_log(
                    _pod_name(pods[-1]), tail_lines=logship.RESULTS_TAIL_LINES
                )
                results = logship.parse_results(tail)
            except Exception as e:
                log.warning(
                    "results not reread", extra={"run_id": run.run_id, "error": str(e)[:200]}
                )
        exit_code = _exit_code(pods)
        if (
            status == FAILED
            and exit_code not in (None, 0)
            and reason == "JOB_FAILED: BackoffLimitExceeded"
        ):
            reason = f"EXIT_CODE: the container exited with {exit_code}"
        self._terminal(run, status, reason=reason, exit_code=exit_code, results=results)

    def _sync_service(
        self, run: Run, deployment: dict[str, Any] | None, pods: list[dict[str, Any]]
    ) -> None:
        if deployment is None:
            # Deleted by hand, or k3s reinstalled: the desired state re-creates it.
            log.warning("service missing from k3s: recreated", extra={"run_id": run.run_id})
            self.store.set_status(run.run_id, "pending", self.now_ms())
            return
        fatal = _fatal_waiting(pods)
        if fatal:
            self._terminal(run, FAILED, reason=fatal)
            self._delete(run.run_id)
            return
        available = int((deployment.get("status") or {}).get("availableReplicas") or 0)
        if run.status == "applied" and available >= 1:
            self._running(run)

    # ── logs ──────────────────────────────────────────────────────────────────

    def ship_logs(self) -> None:
        runs = [r for r in self.store.runs(active=True) if r.status in ("applied", RUNNING)]
        if not runs:
            return
        pods = _index(self.backend.list("Pod", MANAGED_SELECTOR))
        for run in runs:
            run_pods = sorted(pods.get(run.run_id, []), key=_pod_order)
            if run_pods:
                self.ship_logs_for(run, run_pods)

    def ship_logs_for(self, run: Run, pods: list[dict[str, Any]]) -> None:
        limit = self.config.log_max_lines_per_run
        run = self.store.get_run(run.run_id) or run
        if run.log_lines >= limit:
            return
        cursor = logship.Cursor.load(run.log_cursor)
        since = None if cursor.empty else int(self.clock()) - cursor.sec + 5
        lines: list[dict[str, Any]] = []
        for pod in pods:
            try:
                journal = self.backend.read_log(_pod_name(pod), since_seconds=since)
            except Exception as e:
                log.warning("logs not read back", extra={"run_id": run.run_id, "error": str(e)[:200]})
                return
            fresh, cursor = logship.new_lines(journal, cursor)
            lines.extend(fresh)
        if not lines:
            return
        kept, capped = logship.cap(lines, run.log_lines, limit)
        seq = run.log_seq
        with self.store.tx():
            for batch in logship.batches(kept):
                seq += 1
                self.emitter.emit(
                    "log", logship.log_body(run.run_id, seq, batch), run_id=run.run_id
                )
            self.store.set_log_cursor(run.run_id, seq, run.log_lines + len(kept), cursor.dump())
        if capped:
            log.info("log cap reached", extra={"run_id": run.run_id, "limit": limit})

    # ── cleanup ───────────────────────────────────────────────────────────────

    def _delete(self, run_id: str) -> None:
        try:
            self.backend.delete_run(run_id)
        except Exception as e:
            log.warning(
                "run objects not deleted: new attempt at cleanup",
                extra={"run_id": run_id, "error": str(e)[:200]},
            )

    def gc(self) -> None:
        """Deletes what must no longer run: canceled runs, finished or removed services, and the orphan
        ConfigMaps / NetworkPolicies of a Job past its TTL (7 d)."""
        seen: set[str] = set()
        workloads = set()
        for kind in ("Job", "Deployment"):
            for item in self.backend.list(kind, MANAGED_SELECTOR):
                run_id = _run_label(item)
                if run_id:
                    workloads.add(run_id)
                    seen.add(run_id)
        orphans = set()
        for kind in ("ConfigMap", "NetworkPolicy", "Service"):
            for item in self.backend.list(kind, MANAGED_SELECTOR):
                run_id = _run_label(item)
                if run_id:
                    seen.add(run_id)
                    if run_id not in workloads:
                        orphans.add(run_id)
        for run_id in sorted(seen):
            run = self.store.get_run(run_id)
            if run is not None and not run.terminal:
                continue  # pending (interrupted creation) or active: we do not touch it
            if run is None or run.status == KILLED or run.mode == "service" or run_id in orphans:
                self._delete(run_id)

    def k3s_version(self) -> str | None:
        return self.backend.version()
