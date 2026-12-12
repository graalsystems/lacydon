# SPDX-License-Identifier: Apache-2.0
"""Détection de langue par mots-outils : sans dépendance, déterministe, assez sûre pour un filtre.

Ce n'est pas un classifieur général : huit langues d'Europe de l'Ouest, un score de mots courants.
Un texte trop court ou ambigu donne `und`. Le résultat sert de facette de filtrage (`lang`), pas de
décision de sécurité.
"""

from __future__ import annotations

import re

STOPWORDS: dict[str, frozenset[str]] = {
    "fr": frozenset(
        "le la les un une des du de et en est que qui dans pour pas sur au aux avec ce cette ces "
        "sont par plus ne se il elle nous vous ils leur ou mais été être avoir fait comme sans "
        "sous entre aussi tout très dont donc cela ainsi".split()
    ),
    "en": frozenset(
        "the and of to in is that for it as with was be on are by this from or an at have not "
        "which you your can will has but they their all been more if when also there these".split()
    ),
    "de": frozenset(
        "der die das und ist nicht ein eine zu den mit von für auf dem sich des im auch es "
        "wird sind oder aber wie nach bei werden einer dass kann sie wir".split()
    ),
    "es": frozenset(
        "el la los las un una de y en que es por con para se del al su como más pero esto "
        "son está ha fue sin sobre también entre muy todo".split()
    ),
    "it": frozenset(
        "il lo la gli le un una di e che è in per con non si da del della dei sono come più "
        "ma anche questo al nel suo essere hanno".split()
    ),
    "pt": frozenset(
        "o a os as um uma de e que em para com não se do da dos das por mais como mas ao "
        "é são foi também seu sua ou já está muito".split()
    ),
    "nl": frozenset(
        "de het een en van in is dat op te voor met zijn niet aan er maar om ook als bij "
        "nog dan wordt worden naar door deze kan".split()
    ),
}
WORD = re.compile(r"[^\W\d_]+", re.UNICODE)
MIN_HITS = 4


def detect_language(text: str) -> str:
    words = [w.lower() for w in WORD.findall(text[:20000])]
    if len(words) < 10:
        return "und"
    scores = {lang: sum(1 for w in words if w in sw) for lang, sw in STOPWORDS.items()}
    ranked = sorted(scores.items(), key=lambda kv: (-kv[1], kv[0]))
    best, second = ranked[0], ranked[1]
    if best[1] < MIN_HITS or best[1] < second[1] * 1.3:
        return "und"
    return best[0]
