# SPDX-License-Identifier: Apache-2.0
"""Faux services pour les tests : Confluence, Microsoft Graph, Ecphoria (`httpx.MockTransport`).

Chaque faux implémente la partie de l'API que le pipeline emploie, avec la sémantique réelle
dont dépendent les tests (pagination par curseur, `Retry-After`, delta, visibilité par ACL…).
"""
