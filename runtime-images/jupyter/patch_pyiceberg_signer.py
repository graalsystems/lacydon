# SPDX-License-Identifier: Apache-2.0
"""Correctif de pyiceberg 0.12.0 appliqué au build (2026-10-06) : la signature distante S3 en course.

`pyiceberg.io.fsspec._s3` fait, à CHAQUE appel, sur le client S3 du système de fichiers :

    fs.s3.meta.events.unregister(event_name, unique_id=1925)
    fs.s3.meta.events.register_last(event_name, event_function, unique_id=1925)

Or fsspec met les instances en cache : un même `S3FileSystem`, donc un même client, sert à tous les
threads (vérifié dans l'image). Une requête émise par un autre thread entre les deux lignes part SANS
signature — la configuration a désactivé le signataire AWS (`UNSIGNED`) au profit du signataire
distant. Mesuré sur dev le 2026-10-05 : RGW voit le PUT d'un manifeste `anonymous` et répond 403, dès
le second append d'une table (la lecture des manifestes existants tourne alors en parallèle).
`test_signer_race.py` le reproduit (25 591 émissions sur 50 000 sans signataire).

Correctif : le signataire est lié UNE fois par client, par un répartiteur stable qui lit le signataire
courant ; les appels suivants de `_s3` remplacent ce dernier par une affectation (atomique), sans
jamais retirer le gestionnaire. Si s3fs recrée son client, le répartiteur est relié au nouveau au prochain appel de `_s3`.
Le build ÉCHOUE si le texte attendu n'est plus là (version de pyiceberg changée) : relire alors le
code amont, et retirer ce correctif s'il est corrigé.
"""
import pathlib
import sys

import pyiceberg
import pyiceberg.io.fsspec as module

ATTENDU = """    for event_name, event_function in register_events.items():
        fs.s3.meta.events.unregister(event_name, unique_id=1925)
        fs.s3.meta.events.register_last(event_name, event_function, unique_id=1925)
"""

REMPLACEMENT = """    for event_name, event_function in register_events.items():
        _graal_lier_signataire(fs, event_name, event_function)
"""

AIDE = '''

# ── graal (2026-10-06) : liaison du signataire sans fenêtre de course — runtime-images/python/
# patch_pyiceberg_signer.py explique pourquoi. Un répartiteur par (client, évènement), jamais retiré.
import threading as _graal_threading

_GRAAL_VERROU_SIGNATAIRE = _graal_threading.Lock()


def _graal_lier_signataire(fs, event_name, event_function):
    with _GRAAL_VERROU_SIGNATAIRE:
        liens = fs.__dict__.setdefault("_graal_signataires", {})
        lien = liens.get(event_name)
        client = fs.s3
        if lien is None or lien["client"] is not client:
            lien = {"client": client, "signataire": event_function}

            def repartiteur(_lien=lien, **kwargs):
                return _lien["signataire"](**kwargs)

            client.meta.events.unregister(event_name, unique_id=1925)
            client.meta.events.register_last(event_name, repartiteur, unique_id=1925)
            liens[event_name] = lien
        else:
            lien["signataire"] = event_function
'''

if pyiceberg.__version__ != "0.12.0":
    sys.exit(f"pyiceberg {pyiceberg.__version__} : le correctif vise 0.12.0 — relire le code amont")
chemin = pathlib.Path(module.__file__)
texte = chemin.read_text(encoding="utf-8")
if texte.count(ATTENDU) != 1:
    sys.exit(f"{chemin} : le bloc de liaison attendu est absent — correctif inapplicable")
chemin.write_text(texte.replace(ATTENDU, REMPLACEMENT) + AIDE, encoding="utf-8")
print(f"pyiceberg {pyiceberg.__version__} : liaison du signataire S3 corrigée ({chemin})")
