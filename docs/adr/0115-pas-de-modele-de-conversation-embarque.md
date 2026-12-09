# ADR 0115 — Pas de modèle de conversation embarqué : le locataire déclare le sien

**Date** : 2026-11-09 · **Statut** : acceptée (Vincent Devillers) · **Portée** : `deploy/graal` (composant
`llm`), `runtime-images/llm-cpu`, `graal.systems.ai` · **Remplace** le §3 de l'[ADR 0080](0080-passerelle-llm-rag-et-agents-gouvernes.md)
pour la conversation

## Contexte

L'ADR 0080 §3 cuisait Qwen2.5-0.5B dans l'image `llm-cpu` pour que la passerelle réponde sans GPU. Ce modèle
appelle un outil mais ne conclut pas en JSON une fois sur deux (`web/apps/mcp/CLAUDE.md`) : il prouve le chemin
technique, pas un usage. Sur dev et prod, les locataires passent par la passerelle LLM de la plateforme de l'exploitant,
déclarée comme fournisseur.

## Décision

- L'image `llm-cpu` ne sert plus que les vecteurs (`nomic-embed-text`) : le RAG reste local et hors ligne.
- `graal.ai.platform-provider.chat-models` est vide par défaut.
- Un appel qui ne nomme pas de modèle prend le premier modèle de conversation actif du locataire, par ordre
  alphabétique ; sans aucun, `model_required` le dit.
- Le fournisseur reste celui du locataire (`POST /llm/providers`) : aucune clé de plateforme dans le chart.

## Conséquences

- Une installation neuve, hors ligne comprise, n'a pas de conversation tant qu'un fournisseur n'est pas déclaré.
  Assistants, agents intégrés et réponses RAG échouent alors avec une erreur nommée ; la recherche RAG fonctionne.
- `dev/smoke/ia-live.sh` déclare un fournisseur le temps de sa preuve (`GRAAL_IA_LIVE_LLM_*`).
- Le composant `llm` passe de 2 CPU et 3 Gi à 1 CPU et 1 Gi de limites.

## Ce qui ferait changer d'avis

Un client hors ligne qui demande une conversation prête à l'emploi : un modèle utile à cet usage, sur GPU, et non
le retour d'un modèle de démonstration.
