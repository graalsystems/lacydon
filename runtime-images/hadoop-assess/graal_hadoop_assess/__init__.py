# SPDX-License-Identifier: Apache-2.0
"""Évaluation d'un parc Hadoop (ADR 0105, lot H6) : lit le cluster du client, ne lui écrit jamais rien.

Sources : ResourceManager, JobHistory, Oozie, Ranger (API REST), WebHDFS. Chaque source est facultative ; une
source absente ou en échec est NOMMÉE dans le rapport, qui reste valable (rapport partiel). Bibliothèque standard
seulement : HTTP par ``curl`` (SPNEGO avec le ticket de l'init-container ``kinit`` du run, ``--negotiate``).
"""

__version__ = "0.1.0"
