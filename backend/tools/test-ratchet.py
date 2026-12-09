#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Cliquet des tests rouges du backend, nom par nom.

    python3 backend/tools/test-ratchet.py                # depuis la racine du depot
    python3 tools/test-ratchet.py                        # depuis backend/
    python3 tools/test-ratchet.py --elaguer              # retire de la liste les rouges corriges
    python3 tools/test-ratchet.py --key simple           # apres la fusion des poms (C8)

┌─ POURQUOI CE FICHIER EXISTE ────────────────────────────────────────────────┐
│ `testFailureIgnore=true` (backend/pom.xml) fait rendre `verify` en exit 0   │
│ avec 103 rouges herites. Le retirer aujourd'hui peindrait CHAQUE build en   │
│ rouge, donc plus rien ne se lirait. Le garder sans rien d'autre laisse      │
│ passer n'importe quel NOUVEAU rouge. Ce script est l'entre-deux : la liste  │
│ des rouges connus (`known-red-tests.txt`) est le plafond, et un rouge qui   │
│ n'y est pas fait echouer le build.                                         │
│                                                                            │
│ La liste NE FAIT QUE BAISSER. On n'y ajoute jamais une ligne pour faire     │
│ passer un build : on corrige le test, ou on le supprime en le declarant.   │
└─────────────────────────────────────────────────────────────────────────────┘

Identite d'un test (`--key`) :
  module (defaut) : (module Maven, classe SIMPLE, methode). Le paquet peut changer
                    (renommage fr.layer4 -> graal.systems, C5) sans toucher la liste.
  simple          : (classe SIMPLE, methode). Le module peut changer aussi (fusion C8).
Les deux comptent en multi-ensemble : deux `ClientTests#clients` rouges demandent deux lignes.

Lu : `**/target/surefire-reports/TEST-*.xml` sous la racine du backend. failsafe ecrit ses
rapports dans ce MEME dossier (pom racine, `reportsDirectory`) : les classes
`*IntegrationTest(s)` sont donc ecartees par defaut — elles auront leur propre plafond
(C9-5). `--inclure-it` les compte quand meme.

Sortie : 0 si ROUGES <= plafond et aucun rouge inconnu ; 1 si le cliquet mord ;
2 si rien n'a ete lu (aucun rapport = aucune suite lancee, ce n'est PAS « vert »).
"""
import argparse
import collections
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

ICI = os.path.dirname(os.path.abspath(__file__))
RACINE_DEFAUT = os.path.dirname(ICI)
LISTE_DEFAUT = os.path.join(ICI, "known-red-tests.txt")
IT_FAILSAFE = re.compile(r"IntegrationTests?$")


def cle(mode, module, classe, methode):
    simple = classe.split(".")[-1]
    return (simple, methode) if mode == "simple" else (module, simple, methode)


def nom(k):
    return "#".join(k[-2:]) if len(k) == 2 else f"{k[0]} {k[1]}#{k[2]}"


def lire_rapports(racine, inclure_it):
    """[(statut, module, classe, methode)] depuis les rapports surefire/failsafe."""
    lignes, ecartes, illisibles = [], 0, []
    motif = os.path.join(racine, "**", "target", "surefire-reports", "TEST-*.xml")
    for p in sorted(glob.glob(motif, recursive=True)):
        module = os.path.relpath(p, racine).split(os.sep + "target" + os.sep)[0]
        try:
            racine_xml = ET.parse(p).getroot()
        except ET.ParseError:
            illisibles.append(p)
            continue
        for tc in racine_xml.iter("testcase"):
            classe = tc.get("classname") or ""
            if not inclure_it and IT_FAILSAFE.search(classe):
                ecartes += 1
                continue
            if tc.find("failure") is not None:
                statut = "FAIL"
            elif tc.find("error") is not None:
                statut = "ERROR"
            elif tc.find("skipped") is not None:
                statut = "SKIP"
            else:
                statut = "OK"
            lignes.append((statut, module, classe, tc.get("name") or ""))
    return lignes, ecartes, illisibles


def lire_liste(chemin):
    """Lignes « module<TAB>classe<TAB>methode » ; « # » = commentaire."""
    entetes, entrees = [], []
    with open(chemin, encoding="utf-8") as f:
        for n, brute in enumerate(f, 1):
            ligne = brute.rstrip("\n")
            if not ligne.strip() or ligne.lstrip().startswith("#"):
                if not entrees:
                    entetes.append(ligne)
                continue
            champs = ligne.split("\t")
            if len(champs) != 3 or not all(champs):
                sys.exit(f"{chemin}:{n}: attendu « module<TAB>classe<TAB>methode », lu {ligne!r}")
            entrees.append(tuple(champs))
    return entetes, entrees


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--racine", default=RACINE_DEFAUT, help="racine du backend (defaut : ..)")
    ap.add_argument("--liste", default=LISTE_DEFAUT, help="liste des rouges connus")
    ap.add_argument("--key", choices=("module", "simple"), default="module")
    ap.add_argument("--inclure-it", action="store_true",
                    help="compter aussi les *IntegrationTest(s) de failsafe")
    ap.add_argument("--elaguer", action="store_true",
                    help="reecrire la liste SANS les rouges devenus verts ou absents (jamais d'ajout)")
    a = ap.parse_args()

    tests, ecartes, illisibles = lire_rapports(a.racine, a.inclure_it)
    entetes, entrees = lire_liste(a.liste)
    plafond = len(entrees)

    for p in illisibles:
        print(f"AVERTISSEMENT: rapport illisible, ignore : {os.path.relpath(p, a.racine)}")
    if not tests:
        print(f"ERREUR: aucun rapport surefire sous {a.racine}/**/target/surefire-reports.", file=sys.stderr)
        print("       Aucune suite n'a tourne : ce n'est PAS « zero rouge ».", file=sys.stderr)
        return 2

    rouge = lambda s: s in ("FAIL", "ERROR")
    connus = collections.Counter(cle(a.key, *e) for e in entrees)
    rouges = collections.Counter(cle(a.key, m, c, t) for s, m, c, t in tests if rouge(s))
    vus = collections.defaultdict(list)
    for s, m, c, t in tests:
        vus[cle(a.key, m, c, t)].append(s)

    nouveaux = []
    for k, n in sorted(rouges.items()):
        if n > connus.get(k, 0):
            nouveaux.append((k, n - connus.get(k, 0)))
    corriges = sorted(k for k in connus if k in vus and rouges.get(k, 0) < connus[k])
    absents = sorted(k for k in connus if k not in vus)

    total_rouges = sum(rouges.values())
    compte = collections.Counter("ROUGE" if rouge(s) else s for s, *_ in tests)
    print(f"tests={len(tests)} verts={compte['OK']} ignores={compte['SKIP']} rouges={total_rouges}"
          f" (cle={a.key}, *IntegrationTest(s) ecartes={ecartes})")

    if a.elaguer:
        garder, retires = [], []
        restants = collections.Counter(rouges)
        for e in entrees:
            k = cle(a.key, *e)
            if restants[k] > 0:
                restants[k] -= 1
                garder.append(e)
            else:
                retires.append(e)
        with open(a.liste, "w", encoding="utf-8") as f:
            f.write("\n".join(entetes).rstrip("\n") + "\n")
            f.writelines("\t".join(e) + "\n" for e in garder)
        for e in retires:
            print(f"   retire : {e[0]} {e[1]}#{e[2]}")
        print(f"liste elaguee : {plafond} -> {len(garder)} lignes ({len(retires)} retirees)")
        entrees, plafond = garder, len(garder)
        connus = collections.Counter(cle(a.key, *e) for e in entrees)
        corriges, absents = [], []

    echec = False
    if nouveaux:
        echec = True
        print(f"\nNOUVEAUX ROUGES ({sum(n for _, n in nouveaux)}) — absents de {os.path.relpath(a.liste)} :")
        for k, n in nouveaux:
            statuts = ",".join(sorted(set(s for s in vus[k] if rouge(s))))
            print(f"   {nom(k)}  [{statuts}]" + (f"  x{n}" if n > 1 else ""))
        print("   -> corriger le test. On n'ajoute PAS de ligne a la liste pour faire passer un build.")
    if total_rouges > plafond:
        echec = True
        print(f"\nROUGES={total_rouges} > plafond={plafond}")
    if corriges or absents:
        print(f"\nRouges connus qui ne le sont plus ({len(corriges)} verts, {len(absents)} absents) :")
        for k in corriges:
            print(f"   vert   : {nom(k)}")
        for k in absents:
            print(f"   absent : {nom(k)}")
        print("   -> les retirer de la liste : python3 tools/test-ratchet.py --elaguer (depuis backend/),")
        print("      apres un verify COMPLET. Le plafond ne remonte jamais.")

    if echec:
        print("\nCLIQUET : ECHEC")
        return 1
    print(f"\nROUGES={total_rouges} ≤ plafond={plafond}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
