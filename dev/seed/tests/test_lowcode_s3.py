# SPDX-License-Identifier: Apache-2.0
"""LowCodeS3Step: the demo bucket is designated for the project, and the job identity can read and
write it — without which a low-code S3 run gets 400 LOWCODE_S3_BUCKET (fix/lowcode-definition-2)."""

from __future__ import annotations

from types import SimpleNamespace

import pytest

from graal_seed import steps
from graal_seed.steps import PROJECT_LABEL, ROLE_BUCKET_CONTRIBUTOR, LowCodeS3Step

PROJECT = "demo-project"


class FakeApi:
    def __init__(self, objects: dict[str, dict]) -> None:
        self.objects = objects
        self.patches: list[tuple[str, list]] = []

    def find(self, file_or_url_path: str, type_: str, params=None, **criteria):
        obj = self.objects.get(file_or_url_path)
        if obj and all(obj.get(k) == v for k, v in criteria.items()):
            return obj
        return None

    def patch(self, file_or_url_path: str, type_: str, operations: list) -> dict:
        self.patches.append((file_or_url_path, operations))
        bucket = self.objects["/buckets"]
        for op in operations:
            if op["path"] == "/labels":
                bucket["labels"] = dict(op["value"])
            elif op["op"] == "add":
                bucket.setdefault("labels", {})[PROJECT_LABEL] = op["value"]
            elif op["op"] == "remove":
                bucket["labels"].pop(PROJECT_LABEL, None)
        return bucket


@pytest.fixture
def world(monkeypatch):
    bucket = {"id": "b1", "name": "energie-demo", "labels": {"graal.seed": "demo"}}
    identity = {"id": "i1", "name": steps.IDENTITY_NAME}
    grants: list[str] = []
    assignments: list[tuple] = []
    admin = FakeApi({"/buckets": bucket})
    user = FakeApi({"/identities": identity})
    ctx = SimpleNamespace(
        api_admin_user=admin, api_user=user, cfg=SimpleNamespace(bucket="energie-demo"), ids={"project": PROJECT}
    )

    monkeypatch.setattr(steps, "permissions", lambda _c, resource, rid, tp, p: list(grants))

    def assign(_c, role, tp, principal, resource, rid, permission):
        if steps._permission_covered(grants, permission):
            return False
        assignments.append((role, tp, principal, resource, rid))
        grants.extend(["/bucket/*"])
        return True

    monkeypatch.setattr(steps, "assign_if_permission_missing", assign)

    def unassign(_c, principal, resource, rid):
        n = len(assignments)
        assignments.clear()
        return n, ""

    monkeypatch.setattr(steps, "unassign", unassign)
    return SimpleNamespace(ctx=ctx, bucket=bucket, grants=grants, assignments=assignments, admin=admin)


def test_check_reports_what_is_missing_on_a_clean_seed(world):
    state = LowCodeS3Step().verify(world.ctx)
    assert state.status == "absent"
    assert PROJECT_LABEL in state.detail and "/bucket/read" in state.detail and "/bucket/edit" in state.detail


def test_apply_sets_label_and_bucket_contributor_then_check_is_ok(world):
    state = LowCodeS3Step().apply(world.ctx)
    assert state.status == "ok", state.detail
    assert world.bucket["labels"][PROJECT_LABEL] == PROJECT
    assert world.bucket["labels"]["graal.seed"] == "demo"  # the other labels are kept
    assert world.assignments == [(ROLE_BUCKET_CONTRIBUTOR, "client", "i1", "bucket", "b1")]
    assert LowCodeS3Step().verify(world.ctx).status == "ok"


def test_apply_is_idempotent(world):
    LowCodeS3Step().apply(world.ctx)
    patches = len(world.admin.patches)
    state = LowCodeS3Step().apply(world.ctx)
    assert "already there" in state.detail
    assert len(world.admin.patches) == patches  # the label is not set again
    assert len(world.assignments) == 1


def test_json_patch_path_escapes_the_label_slash(world):
    LowCodeS3Step().apply(world.ctx)
    file_or_url_path = world.admin.patches[0][1][0]["path"]
    assert file_or_url_path == "/labels/graal.systems~1project"


def test_a_tenant_wide_role_is_not_bucket_contributor(world):
    # GET /permissions also brings up the roles set at tenant level (/job/*, /project/*…).
    world.grants.extend(["/job/*", "/project/*"])
    assert "/bucket/edit" in LowCodeS3Step().verify(world.ctx).detail


def test_reset_removes_the_label_and_assignments(world):
    LowCodeS3Step().apply(world.ctx)
    state = LowCodeS3Step().delete(world.ctx)
    assert state.status == "ok", state.detail
    assert PROJECT_LABEL not in world.bucket["labels"]
    assert world.assignments == []


def test_reset_does_not_remove_a_label_naming_another_project(world):
    world.bucket["labels"][PROJECT_LABEL] = "another-project"
    LowCodeS3Step().delete(world.ctx)
    assert world.bucket["labels"][PROJECT_LABEL] == "another-project"


def test_without_bucket_or_identity_nothing_is_sent(world):
    world.admin.objects.clear()
    assert LowCodeS3Step().verify(world.ctx).status == "absent"
    assert LowCodeS3Step().apply(world.ctx).status == "blocked"
