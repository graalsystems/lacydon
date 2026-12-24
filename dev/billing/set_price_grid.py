# SPDX-License-Identifier: Apache-2.0
"""Sets the SaaS price list (ADR 0089) on a graal platform, through the API, with the `graal-seed` machine token.

    GRAAL_SEED_CLIENT_SECRET=… python3 -I dev/billing/set_price_grid.py --api <url>/api/v1 --keycloak <url> [--apply]

Without `--apply`: writes nothing, shows the plan (prices to create, to change, identical, extra). With it: creates
the missing prices (`POST /prices`) and changes the differing amounts (`PATCH /prices/{id}`). A price present on the
platform but absent from the file is never deleted (it may carry usage): it is reported. The secret only goes through
this process's environment; it is neither displayed nor written.
"""
import argparse
import csv
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from decimal import Decimal
from pathlib import Path

PRICE_GRID = Path(__file__).with_name("saas-price-grid.csv")
# The contract's media types: without them, no route matches and the contract fallback returns 501.
PRICES = "application/vnd.graal.systems.v1.price+json"
PATCH = "application/json-patch+json"


def call(http_method, url, token=None, body=None, headers=None, shape=False):
    dataset = None
    h = dict(headers or {})
    if body is not None:
        if shape:
            dataset = urllib.parse.urlencode(body).encode()
            h["Content-Type"] = "application/x-www-form-urlencoded"
        else:
            dataset = json.dumps(body).encode()
            h["Content-Type"] = PATCH if http_method == "PATCH" else PRICES
    if not shape:
        h.setdefault("Accept", PRICES)
    if token:
        h["Authorization"] = f"Bearer {token}"
    query_text = urllib.request.Request(url, data=dataset, method=http_method, headers=h)
    try:
        with urllib.request.urlopen(query_text, timeout=30) as r:
            text_value = r.read().decode() or "null"
            return r.status, json.loads(text_value)
    except urllib.error.HTTPError as e:
        text_value = e.read().decode()
        try:
            return e.code, json.loads(text_value)
        except ValueError:
            return e.code, text_value[:300]


def price_list(api, token):
    price_value, page = [], 0
    while True:
        code, body = call("GET", f"{api}/prices?page={page}&size=100", token, headers={"X-Tenant": "graal-admin"})
        if code != 200:
            sys.exit(f"GET /prices → {code} {body}")
        lot = body.get("content", body) if isinstance(body, dict) else body
        price_value += lot
        if not isinstance(body, dict) or body.get("last", True) or not lot:
            return price_value
        page += 1


def amount(p):
    a = p.get("amount")
    return Decimal(str(a.get("amount") if isinstance(a, dict) else a))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--api", required=True)
    ap.add_argument("--keycloak", required=True)
    ap.add_argument("--realm", default="admin")
    ap.add_argument("--client", default="graal-seed")
    ap.add_argument("--apply", action="store_true")
    a = ap.parse_args()
    # Prod has no `graal-seed` machine client (created on dev only): a platform administrator
    # token obtained through the console (GRAAL_ACCESS_TOKEN) replaces it.
    token = os.environ.get("GRAAL_ACCESS_TOKEN")
    if not token:
        secret = os.environ.get("GRAAL_SEED_CLIENT_SECRET")
        if not secret:
            sys.exit("neither GRAAL_ACCESS_TOKEN nor GRAAL_SEED_CLIENT_SECRET in the environment")
        code, rendered_output = call("POST", f"{a.keycloak.rstrip('/')}/realms/{a.realm}/protocol/openid-connect/token",
                            body={"grant_type": "client_credentials", "client_id": a.client, "client_secret": secret}, shape=True)
        if code != 200:
            sys.exit(f"token refused: {code} {rendered_output.get('error') if isinstance(rendered_output, dict) else ''}")
        token = rendered_output["access_token"]
    api = a.api.rstrip("/")

    lines = [l for l in PRICE_GRID.read_text(encoding="utf-8").splitlines() if l.strip() and not l.startswith("#")]
    expected_items = list(csv.DictReader(lines, delimiter=";"))
    presents = {(p["product_type"].upper(), p["product_reference"]): p for p in price_list(api, token)}
    to_create, to_change, identical = [], [], 0
    for line in expected_items:
        key_name = (line["product_type"].upper(), line["product_reference"])
        wanted = Decimal(line["amount"])
        p = presents.get(key_name)
        if p is None:
            to_create.append(line)
        elif amount(p) != wanted or str((p.get("amount") or {}).get("currency", line["currency"])) != line["currency"]:
            to_change.append((p, line))
        else:
            identical += 1
    surplus = sorted(set(presents) - {(l["product_type"].upper(), l["product_reference"]) for l in expected_items})
    print(f"grid: {len(expected_items)} prices; to create {len(to_create)}, to change {len(to_change)}, identical {identical}, "
          f"present outside the grid {len(surplus)}")
    for l in to_create:
        print(f"  + {l['product_reference']} {l['amount']} {l['currency']}")
    for p, l in to_change:
        print(f"  ~ {l['product_reference']} {amount(p)} → {l['amount']} {l['currency']}")
    for t, r in surplus:
        print(f"  ! outside the grid, left in place: {t}/{r}")
    if not a.apply:
        print("plan only (--apply to write)")
        return
    errors = 0
    for l in to_create:
        code, body = call("POST", f"{api}/prices", token, {"product_type": l["product_type"], "product_reference": l["product_reference"],
                                                              "amount": {"amount": l["amount"], "currency": l["currency"]}},
                            headers={"X-Tenant": "graal-admin"})
        if code not in (200, 201):
            errors += 1
            print(f"  ✗ POST {l['product_reference']} → {code} {str(body)[:200]}")
    for p, l in to_change:
        patch = [{"op": "replace", "path": "/amount", "value": {"amount": l["amount"], "currency": l["currency"]}}]
        code, body = call("PATCH", f"{api}/prices/{p['id']}", token, patch, headers={"X-Tenant": "graal-admin"})
        if code not in (200, 204):
            errors += 1
            print(f"  ✗ PATCH {l['product_reference']} → {code} {str(body)[:200]}")
    remaining_items = {(p["product_type"].upper(), p["product_reference"]): amount(p) for p in price_list(api, token)}
    fake = [l["product_reference"] for l in expected_items
            if remaining_items.get((l["product_type"].upper(), l["product_reference"])) != Decimal(l["amount"])]
    print(f"read back: {len(expected_items) - len(fake)}/{len(expected_items)} prices compliant" + (f"; mismatches: {fake}" if fake else ""))
    if errors or fake:
        sys.exit(1)


if __name__ == "__main__":
    main()
