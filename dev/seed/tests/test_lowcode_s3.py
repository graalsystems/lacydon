# SPDX-License-Identifier: Apache-2.0
"""EtapeLowCodeS3 : le bucket de la démo est désigné pour le projet, et l'identité du job peut le lire et
l'écrire — sans quoi un run low-code S3 reçoit 400 LOWCODE_S3_BUCKET (fix/lowcode-definition-2)."""

from __future__ import annotations

from types import SimpleNamespace

import pytest

from graal_seed import etapes
from graal_seed.etapes import LABEL_PROJET, ROLE_BUCKET_CONTRIBUTOR, EtapeLowCodeS3

PROJET = "projet-demo"


class FausseApi:
    def __init__(self, objets: dict[str, dict]) -> None:
        self.objets = objets
        self.patches: list[tuple[str, list]] = []

    def trouver(self, chemin: str, type_: str, params=None, **criteres):
        objet = self.objets.get(chemin)
        if objet and all(objet.get(k) == v for k, v in criteres.items()):
            return objet
        return None

    def patch(self, chemin: str, type_: str, operations: list) -> dict:
        self.patches.append((chemin, operations))
        bucket = self.objets["/buckets"]
        for op in operations:
            if op["path"] == "/labels":
                bucket["labels"] = dict(op["value"])
            elif op["op"] == "add":
                bucket.setdefault("labels", {})[LABEL_PROJET] = op["value"]
            elif op["op"] == "remove":
                bucket["labels"].pop(LABEL_PROJET, None)
        return bucket


@pytest.fixture
def monde(monkeypatch):
    bucket = {"id": "b1", "name": "energie-demo", "labels": {"graal.seed": "demo"}}
    identite = {"id": "i1", "name": etapes.NOM_IDENTITE}
    droits: list[str] = []
    affectations: list[tuple] = []
    admin = FausseApi({"/buckets": bucket})
    user = FausseApi({"/identities": identite})
    ctx = SimpleNamespace(
        api_admin_user=admin, api_user=user, cfg=SimpleNamespace(bucket="energie-demo"), ids={"projet": PROJET}
    )

    monkeypatch.setattr(etapes, "permissions", lambda _c, ressource, rid, tp, p: list(droits))

    def affecter(_c, role, tp, principal, ressource, rid, permission):
        if etapes._permission_couverte(droits, permission):
            return False
        affectations.append((role, tp, principal, ressource, rid))
        droits.extend(["/bucket/*"])
        return True

    monkeypatch.setattr(etapes, "affecter_si_permission_manquante", affecter)

    def desaffecter(_c, principal, ressource, rid):
        n = len(affectations)
        affectations.clear()
        return n, ""

    monkeypatch.setattr(etapes, "desaffecter", desaffecter)
    return SimpleNamespace(ctx=ctx, bucket=bucket, droits=droits, affectations=affectations, admin=admin)


def test_check_dit_ce_qui_manque_sur_un_seed_propre(monde):
    etat = EtapeLowCodeS3().verifier(monde.ctx)
    assert etat.statut == "absent"
    assert LABEL_PROJET in etat.detail and "/bucket/read" in etat.detail and "/bucket/edit" in etat.detail


def test_appliquer_pose_le_label_et_bucket_contributor_puis_check_est_ok(monde):
    etat = EtapeLowCodeS3().appliquer(monde.ctx)
    assert etat.statut == "ok", etat.detail
    assert monde.bucket["labels"][LABEL_PROJET] == PROJET
    assert monde.bucket["labels"]["graal.seed"] == "demo"  # les autres labels sont gardés
    assert monde.affectations == [(ROLE_BUCKET_CONTRIBUTOR, "client", "i1", "bucket", "b1")]
    assert EtapeLowCodeS3().verifier(monde.ctx).statut == "ok"


def test_appliquer_est_idempotent(monde):
    EtapeLowCodeS3().appliquer(monde.ctx)
    patches = len(monde.admin.patches)
    etat = EtapeLowCodeS3().appliquer(monde.ctx)
    assert "déjà là" in etat.detail
    assert len(monde.admin.patches) == patches  # le label n'est pas re-posé
    assert len(monde.affectations) == 1


def test_le_chemin_json_patch_echappe_le_slash_du_label(monde):
    EtapeLowCodeS3().appliquer(monde.ctx)
    chemin = monde.admin.patches[0][1][0]["path"]
    assert chemin == "/labels/graal.systems~1project"


def test_un_role_tenant_wide_ne_vaut_pas_bucket_contributor(monde):
    # GET /permissions remonte aussi les rôles posés au niveau tenant (/job/*, /project/*…).
    monde.droits.extend(["/job/*", "/project/*"])
    assert "/bucket/edit" in EtapeLowCodeS3().verifier(monde.ctx).detail


def test_reset_retire_le_label_et_les_affectations(monde):
    EtapeLowCodeS3().appliquer(monde.ctx)
    etat = EtapeLowCodeS3().supprimer(monde.ctx)
    assert etat.statut == "ok", etat.detail
    assert LABEL_PROJET not in monde.bucket["labels"]
    assert monde.affectations == []


def test_reset_ne_retire_pas_un_label_qui_designe_un_autre_projet(monde):
    monde.bucket["labels"][LABEL_PROJET] = "un-autre-projet"
    EtapeLowCodeS3().supprimer(monde.ctx)
    assert monde.bucket["labels"][LABEL_PROJET] == "un-autre-projet"


def test_sans_bucket_ni_identite_rien_ne_part(monde):
    monde.admin.objets.clear()
    assert EtapeLowCodeS3().verifier(monde.ctx).statut == "absent"
    assert EtapeLowCodeS3().appliquer(monde.ctx).statut == "bloque"
