# SPDX-License-Identifier: Apache-2.0
"""Corpus de démonstration partagé par les tests : un espace Confluence et une bibliothèque SharePoint."""

from __future__ import annotations

import random

from graal_corpus.fakes.graph import group_grant, user_grant

SITE = "contoso.sharepoint.com,aaaa1111,bbbb2222"
DRIVE = "b!drive01"
SP_CONTAINER = f"{SITE}/{DRIVE}"

LOREM = (
    "Ce document décrit la procédure de déploiement des applications sur la plateforme. "
    "Il explique les étapes, les responsabilités de chaque équipe et les contrôles à faire "
    "avant la mise en production, dans les délais prévus par le plan de continuité. "
)


WORDS = (
    "le la les de du des et en est dans pour avec sur par une un au aux ce que qui "
    "serveur base réseau sauvegarde incident procédure client contrat budget équipe "
    "projet livraison module version migration sécurité accès rapport audit calendrier "
    "formation fournisseur facture commande stock atelier maintenance qualité risque "
    "réunion décision objectif indicateur périmètre planning licence support ticket"
).split()


def prose(topic: str, n: int = 2) -> str:
    """Un texte français plausible, propre au sujet : deux sujets ne sont jamais des quasi-doublons."""
    rng = random.Random(topic)
    return f"{topic}. " + " ".join(rng.choice(WORDS) for _ in range(45 * n)) + "."


def seed_confluence(fake):  # type: ignore[no-untyped-def]
    """Espace ENG : 2 personnes nommées + un groupe ; 5 pages dont deux restreintes."""
    fake.add_user("u-alice", "Alice@X.fr", "Alice")
    fake.add_user("u-bob", None, "Bob (email masqué)")
    fake.add_user("u-carol", "carol@x.fr", "Carol")
    fake.add_user("u-dave", "dave@x.fr", "Dave")
    fake.add_user("u-author", "author@x.fr", "Auteur Page")
    fake.add_group("g-eng", "engineers", ["u-carol", "u-dave"])
    fake.add_space("ENG", [("user", "u-alice"), ("user", "u-bob"), ("group", "g-eng")])
    ids = {
        "home": fake.add_page(
            "ENG",
            "Accueil",
            f"<h1>Accueil</h1><p>{prose('Accueil')}</p>",
            page_id="1001",
            labels=["onboarding", "public"],
        ),
        "deploy": fake.add_page(
            "ENG",
            "Déploiement",
            f"<h1>Déploiement</h1><p>{prose('Déploiement')}</p>",
            page_id="1002",
        ),
        "secret": fake.add_page(
            "ENG",
            "Salaires",
            f"<h1>Salaires</h1><p>{prose('Salaires')}</p>",
            page_id="1003",
            users=["u-alice"],
        ),
        "child": fake.add_page(
            "ENG",
            "Détail salaires",
            f"<h1>Détail</h1><p>{prose('Détail')}</p>",
            page_id="1004",
            parent="1003",
            users=["u-alice", "u-bob"],
        ),
        "plain": fake.add_page(
            "ENG",
            "Runbook",
            f"<h1>Runbook</h1><p>{prose('Runbook')}</p>",
            page_id="1005",
        ),
    }
    return ids


def seed_sharepoint(fake):  # type: ignore[no-untyped-def]
    """Bibliothèque : un dossier restreint à un groupe, un dossier ouvert, trois fichiers texte."""
    fake.add_user("e-alice", "alice@x.fr")
    fake.add_user("e-bob", "bob@x.fr")
    fake.add_user("e-carol", "carol@x.fr")
    fake.add_group("eg-sales", ["e-alice", "e-carol"])
    fake.add_site(SITE, "ventes", [DRIVE])
    fake.add_folder(
        DRIVE, "f-open", "Public", perms=[group_grant("eg-sales"), user_grant("e-bob")]
    )
    fake.add_folder(DRIVE, "f-hr", "RH", perms=[user_grant("e-alice")])
    fake.add_file(
        DRIVE, "i-1", "politique.md", prose("Politique").encode(), parent="f-open"
    )
    fake.add_file(DRIVE, "i-2", "contrat.md", prose("Contrat").encode(), parent="f-hr")
    fake.add_file(DRIVE, "i-3", "notes.txt", prose("Notes").encode(), parent="f-open")
