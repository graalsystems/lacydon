#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Is every MANDATORY Infisical key guarded by the preflight?

The `preflight-secrets` guard (ADR 0005) exists because the Infisical operator
**does not fail** on a key missing from the vault: it materializes the literal
string `<no value>` and declares itself `Ready`. The pod starts, the object is green,
and the value is wrong.

This check closes the hole of the guard itself: `api.requiredSecretKeys` is a list
**written by hand** in `deploy/graal/values.yaml`, whereas the vault keys are
consumed by **all three charts**. A key added in
`deploy/keycloak` appears nowhere in this list, and nothing says so.

Measured on 2026-09-26, this was already the case for **two** keys:

    GRAAL_SEED_CLIENT_SECRET   consumed WITHOUT `optional` by deploy/keycloak
    PLATFORM_ADMIN_PASSWORD    same

Absent from the vault, Keycloak therefore imported the `admin` realm with the string
`<no value>` as the secret of the `graal-seed` client and as the password of
`platform-admin`. The pod is `Ready`, the realm is "imported", and **neither the seed
nor the smoke can obtain a single token any more** — without anything having failed.

Rule applied: a `secretKeyRef` reference to the application Secret
(`graal-app-secrets`) **without `optional: true`** is a hard dependency; it must
appear in the preflight list. With `optional: true`, it must be absent from it —
otherwise we make mandatory what was declared degradable.

    helm template … | deploy/check-vault-keys.py --preflight-from deploy/graal/values.yaml
"""
from __future__ import annotations

import argparse
import re
import sys

import yaml


def refs(docs, secret: str) -> tuple[set[str], set[str]]:
    """The keys of the application Secret, split into mandatory / optional.

    Those of the guard itself do not count: it reads the list this check judges.
    """
    required_keys: set[str] = set()
    optional_keys: set[str] = set()

    def visit(node, expected_secret: str) -> None:
        if isinstance(node, dict):
            if node.get("name") == "preflight-secrets":
                return
            ref = node.get("secretKeyRef")
            if isinstance(ref, dict) and ref.get("name") == expected_secret and ref.get("key"):
                (optional_keys if ref.get("optional") else required_keys).add(str(ref["key"]))
            # A key mounted as a FILE (a `secret` volume with `items`, e.g. Trino's JWT key)
            # is a consumption just like a `secretKeyRef`.
            vol = node.get("secret")
            if isinstance(vol, dict) and vol.get("secretName") == expected_secret:
                for item in vol.get("items") or []:
                    if isinstance(item, dict) and item.get("key"):
                        (optional_keys if vol.get("optional") else required_keys).add(str(item["key"]))
            for value in node.values():
                visit(value, expected_secret)
        elif isinstance(node, list):
            for value in node:
                visit(value, expected_secret)

    for doc in docs:
        if doc:
            visit(doc, secret)
    return required_keys, optional_keys


def preflight_keys(file_or_url_path: str, trino_rest: bool = False) -> list[str]:
    """The `api.requiredSecretKeys` list as it is WRITTEN in the values.

    We read the values and not the render: the render only carries the guard's shell
    script, and extracting the list from it with a regular expression would break at
    the first change of wording. The keys added CONDITIONALLY by the
    template (the two SMTP keys when `api.smtp.auth` is `true`) are therefore
    absent here: they are handled separately, further down.
    """
    with open(file_or_url_path, encoding="utf-8") as f:
        values = yaml.safe_load(f)
    # One guard per workload that reads the vault, same `graal.secretPreflightFor` helper: the API
    # (`api.requiredSecretKeys`), the platform's Trino (`trino.requiredSecretKeys`, or
    # `trino.restRequiredSecretKeys` when the render is in `trino.catalog.type: rest` mode) and the
    # Iceberg REST catalog, Polaris (`polaris.requiredSecretKeys`) — ADR 0084, ADR 0087.
    v = values or {}
    trino = v.get("trino") or {}
    return list((v.get("api") or {}).get("requiredSecretKeys") or []) \
        + list(trino.get("restRequiredSecretKeys" if trino_rest else "requiredSecretKeys") or []) \
        + list((v.get("polaris") or {}).get("requiredSecretKeys") or [])


SECRET = "graal-app-secrets"

# Added by `_helpers.tpl` when the mail relay is authenticated, so
# absent from `requiredSecretKeys`. The template makes them mandatory exactly
# when `api.smtp.auth` is "true"; this check cannot know which
# values it was rendered with, so it accepts them on both sides.
CONDITIONAL = {"SMTP_USERNAME", "SMTP_PASSWORD",
                   # Consumed only by the MLflow pod (`mlflow.enabled`), which carries ITS
                   # `preflight-secrets` guard on these two keys (templates/mlflow.yaml): the
                   # graal-api guard does not run in this pod and must not require them.
                   "MLFLOW_S3_ACCESS_KEY_ID", "MLFLOW_S3_SECRET_ACCESS_KEY"}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--preflight-from", default="deploy/graal/values.yaml")
    parser.add_argument("--name", default="")
    # The NAME of the application Secret: `graal-app-secrets` in the operator profile (Infisical),
    # that of `existingSecret` in the vanilla profile. A wrong name would find
    # no reference and would say "everything is guarded" for the wrong reasons:
    # hence the refusal of a render without any mandatory key, further down.
    parser.add_argument("--secret", default=SECRET)
    # Render in `trino.catalog.type: rest` mode (ADR 0084, Polaris: ADR 0087): the list of Trino's
    # guard is `trino.restRequiredSecretKeys` (no more S3 key in Trino, the `trino-catalog`
    # client secret).
    parser.add_argument("--trino-rest", action="store_true")
    args = parser.parse_args()

    docs = list(yaml.safe_load_all(sys.stdin))
    required_keys, optional_keys = refs(docs, args.secret)
    if not required_keys:
        print(f"{args.name}: ✗ no reference to Secret '{args.secret}' in the render — "
              "wrong Secret name, or empty render: nothing was checked.", file=sys.stderr)
        return 1
    # Trino's mode is read in the RENDER, per environment: the operator profile concatenates dev and prod, which
    # may have been one in rest, the other in jdbc during the switchover (ADR 0087). Trino's guard requires
    # `trino.requiredSecretKeys` for a jdbc render, `trino.restRequiredSecretKeys` for a rest render: we take the
    # list of the modes PRESENT — not the default jdbc one when no render is jdbc any more (otherwise Trino's
    # S3 keys, now optional on the graal-api side, would pass as required).
    def render_mode(mode: str) -> bool:
        return any(isinstance(d, dict) and d.get("kind") == "ConfigMap"
                   and f"iceberg.catalog.type={mode}" in str((d.get("data") or {}).get("catalog.properties") or "")
                   for d in docs)
    rest_render, jdbc_render = args.trino_rest or render_mode("rest"), render_mode("jdbc")
    kept_keys: set[str] = set()
    if jdbc_render or not rest_render:
        kept_keys |= set(preflight_keys(args.preflight_from, False))
    if rest_render:
        kept_keys |= set(preflight_keys(args.preflight_from, True))
    # Step 3 of the switchover (ADR 0087, `trino.catalog.restShadow`): the template adds to Trino's guard the
    # `trino-catalog` client secret when it renders the `iceberg_rest` shadow catalog — same condition, read in
    # the render.
    if any(isinstance(d, dict) and d.get("kind") == "ConfigMap" and "iceberg_rest.properties" in (d.get("data") or {}) for d in docs):
        kept_keys.add("POLARIS_TRINO_CLIENT_SECRET")

    prefix_value = f"{args.name} : " if args.name else ""
    findings: list[str] = []

    unkept_keys = sorted(required_keys - kept_keys - CONDITIONAL)
    if unkept_keys:
        findings.append(
            "keys consumed WITHOUT `optional` and ABSENT from preflight — absent from the vault, "
            "they will be worth the string '<no value>' and the pod will start anyway: "
            + " ".join(unkept_keys)
        )

    kept_optional = sorted((optional_keys - required_keys) & kept_keys)
    if kept_optional:
        findings.append(
            "keys declared `optional: true` AND required by preflight — what was declared "
            "degradable is made mandatory, one must choose: " + " ".join(kept_optional)
        )

    phantoms = sorted(kept_keys - required_keys - optional_keys)
    if phantoms:
        findings.append(
            "keys required by preflight and consumed by NO chart — the guard watches "
            "keys that are used for nothing, which reassures without guarding anything: " + " ".join(phantoms)
        )

    if findings:
        for finding in findings:
            print(f"{prefix_value}✗ {finding}", file=sys.stderr)
        return 1

    print(
        f"{prefix_value}{len(required_keys)} mandatory vault keys, all guarded by preflight "
        f"({len(optional_keys)} optional, not required)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
