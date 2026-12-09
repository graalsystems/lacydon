# SPDX-License-Identifier: Apache-2.0
"""Pose la grille de prix SaaS (ADR 0089) sur une plateforme graal, par l'API, avec le jeton machine `graal-seed`.

    GRAAL_SEED_CLIENT_SECRET=… python3 -I dev/billing/poser_grille.py --api <url>/api/v1 --keycloak <url> [--appliquer]

Sans `--appliquer` : n'écrit rien, affiche le plan (prix à créer, à changer, identiques, en trop). Avec : crée les prix
manquants (`POST /prices`) et change les montants différents (`PATCH /prices/{id}`). Un prix présent sur la plateforme
mais absent du fichier n'est jamais supprimé (il peut porter de l'usage) : il est signalé. Le secret ne passe que par
l'environnement de ce processus ; il n'est ni affiché ni écrit.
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

GRILLE = Path(__file__).with_name("grille-saas.csv")
# Les media types du contrat : sans eux, aucune route ne correspond et le repli du contrat rend 501.
PRIX = "application/vnd.graal.systems.v1.price+json"
PATCH = "application/json-patch+json"


def appel(methode, url, jeton=None, corps=None, entetes=None, forme=False):
    donnees = None
    h = dict(entetes or {})
    if corps is not None:
        if forme:
            donnees = urllib.parse.urlencode(corps).encode()
            h["Content-Type"] = "application/x-www-form-urlencoded"
        else:
            donnees = json.dumps(corps).encode()
            h["Content-Type"] = PATCH if methode == "PATCH" else PRIX
    if not forme:
        h.setdefault("Accept", PRIX)
    if jeton:
        h["Authorization"] = f"Bearer {jeton}"
    requete = urllib.request.Request(url, data=donnees, method=methode, headers=h)
    try:
        with urllib.request.urlopen(requete, timeout=30) as r:
            texte = r.read().decode() or "null"
            return r.status, json.loads(texte)
    except urllib.error.HTTPError as e:
        texte = e.read().decode()
        try:
            return e.code, json.loads(texte)
        except ValueError:
            return e.code, texte[:300]


def liste_prix(api, jeton):
    prix, page = [], 0
    while True:
        code, corps = appel("GET", f"{api}/prices?page={page}&size=100", jeton, entetes={"X-Tenant": "graal-admin"})
        if code != 200:
            sys.exit(f"GET /prices → {code} {corps}")
        lot = corps.get("content", corps) if isinstance(corps, dict) else corps
        prix += lot
        if not isinstance(corps, dict) or corps.get("last", True) or not lot:
            return prix
        page += 1


def montant(p):
    a = p.get("amount")
    return Decimal(str(a.get("amount") if isinstance(a, dict) else a))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--api", required=True)
    ap.add_argument("--keycloak", required=True)
    ap.add_argument("--realm", default="admin")
    ap.add_argument("--client", default="graal-seed")
    ap.add_argument("--appliquer", action="store_true")
    a = ap.parse_args()
    # Prod n'a pas de client machine `graal-seed` (créé sur dev seulement) : un jeton d'administrateur de la
    # plateforme obtenu par la console (GRAAL_ACCESS_TOKEN) le remplace.
    jeton = os.environ.get("GRAAL_ACCESS_TOKEN")
    if not jeton:
        secret = os.environ.get("GRAAL_SEED_CLIENT_SECRET")
        if not secret:
            sys.exit("ni GRAAL_ACCESS_TOKEN ni GRAAL_SEED_CLIENT_SECRET dans l'environnement")
        code, rendu = appel("POST", f"{a.keycloak.rstrip('/')}/realms/{a.realm}/protocol/openid-connect/token",
                            corps={"grant_type": "client_credentials", "client_id": a.client, "client_secret": secret}, forme=True)
        if code != 200:
            sys.exit(f"jeton refusé : {code} {rendu.get('error') if isinstance(rendu, dict) else ''}")
        jeton = rendu["access_token"]
    api = a.api.rstrip("/")

    lignes = [l for l in GRILLE.read_text(encoding="utf-8").splitlines() if l.strip() and not l.startswith("#")]
    attendus = list(csv.DictReader(lignes, delimiter=";"))
    presents = {(p["product_type"].upper(), p["product_reference"]): p for p in liste_prix(api, jeton)}
    a_creer, a_changer, identiques = [], [], 0
    for ligne in attendus:
        cle = (ligne["product_type"].upper(), ligne["product_reference"])
        voulu = Decimal(ligne["amount"])
        p = presents.get(cle)
        if p is None:
            a_creer.append(ligne)
        elif montant(p) != voulu or str((p.get("amount") or {}).get("currency", ligne["currency"])) != ligne["currency"]:
            a_changer.append((p, ligne))
        else:
            identiques += 1
    en_trop = sorted(set(presents) - {(l["product_type"].upper(), l["product_reference"]) for l in attendus})
    print(f"grille : {len(attendus)} prix ; à créer {len(a_creer)}, à changer {len(a_changer)}, identiques {identiques}, "
          f"présents hors grille {len(en_trop)}")
    for l in a_creer:
        print(f"  + {l['product_reference']} {l['amount']} {l['currency']}")
    for p, l in a_changer:
        print(f"  ~ {l['product_reference']} {montant(p)} → {l['amount']} {l['currency']}")
    for t, r in en_trop:
        print(f"  ! hors grille, laissé en place : {t}/{r}")
    if not a.appliquer:
        print("plan seulement (--appliquer pour écrire)")
        return
    erreurs = 0
    for l in a_creer:
        code, corps = appel("POST", f"{api}/prices", jeton, {"product_type": l["product_type"], "product_reference": l["product_reference"],
                                                              "amount": {"amount": l["amount"], "currency": l["currency"]}},
                            entetes={"X-Tenant": "graal-admin"})
        if code not in (200, 201):
            erreurs += 1
            print(f"  ✗ POST {l['product_reference']} → {code} {str(corps)[:200]}")
    for p, l in a_changer:
        patch = [{"op": "replace", "path": "/amount", "value": {"amount": l["amount"], "currency": l["currency"]}}]
        code, corps = appel("PATCH", f"{api}/prices/{p['id']}", jeton, patch, entetes={"X-Tenant": "graal-admin"})
        if code not in (200, 204):
            erreurs += 1
            print(f"  ✗ PATCH {l['product_reference']} → {code} {str(corps)[:200]}")
    restants = {(p["product_type"].upper(), p["product_reference"]): montant(p) for p in liste_prix(api, jeton)}
    faux = [l["product_reference"] for l in attendus
            if restants.get((l["product_type"].upper(), l["product_reference"])) != Decimal(l["amount"])]
    print(f"relu : {len(attendus) - len(faux)}/{len(attendus)} prix conformes" + (f" ; écarts : {faux}" if faux else ""))
    if erreurs or faux:
        sys.exit(1)


if __name__ == "__main__":
    main()
