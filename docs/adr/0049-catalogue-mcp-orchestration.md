# ADR 0049 — Le catalogue MCP passe à 67 outils : planification des workflows, backfills, déclencheurs

**Date** : 2026-10-11 · **Statut** : proposée (le compte attend la validation de Vincent, comme celui de
l'ADR 0033) · **Portée** : `web/apps/mcp/` · **Amende** : l'[ADR 0033](0033-catalogue-mcp-gabarits-espaces-social.md)
(le compte) et le filet anti-secrets de `src/api/redact.ts`

## Contexte

L'orchestration ([ADR 0046](0046-l-orchestration-vit-en-base-workflows-reprises-rattrapage-declencheurs.md))
ajoute au contrat la planification cron des workflows (avec rattrapage), les backfills, les tentatives
d'étape d'un run de workflow et les déclencheurs sur événement. La revue du 28/09 relevait aussi que
`schedule_job` « répondait 200 sans rien faire » : vérifié le 2026-10-10, il PATCHe bien
`/jobs/{id}/schedule`, mais un remplacement d'un cron existant perdait le fuseau, le `catch_up`, le
`device_id`, et changeait d'infrastructure.

## Décision

1. **Le catalogue MCP passe de 58 à 67 outils — 45 lecture, 22 écriture dont 6 destructifs, 61 par
   défaut.** Ajouts : `schedule_workflow`, `create_backfill`, `get_backfill`, `get_workflow_run_steps`,
   `list_triggers`, `create_trigger`, `list_trigger_events` ; destructifs, enregistrés seulement avec
   `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` : `cancel_backfill`, `delete_trigger`. `schedule_job` prend `catch_up`
   (none, last, all) et garde ce que le cron existant portait.
2. **`create_trigger` est l'unique exception au filet anti-secrets** (`RevealedSecret`, outil marqué
   `revealsSecret`) : le secret HMAC d'un webhook n'existe en clair qu'une fois, dans la réponse de
   création ; l'outil le rend à l'agent avec l'URL publique (`hook_url` de l'API) et la règle de signature.
   Aucun autre outil ne peut rendre un secret ; un `RevealedSecret` produit ailleurs reste caviardé.

## Conséquences

- Mesure : `pnpm -C web/apps/mcp tools` (67, 61 par défaut) ; `pnpm -C web/apps/mcp test` : 806 tests verts
  contre le faux serveur (2026-10-10) ; le site et les documents qui citent le compte sont alignés.
- Un agent peut créer un déclencheur qui lance des runs : le droit reste celui de l'API (lancer la cible,
  lire la source), et chaque écriture laisse sa ligne au journal d'audit.

## Ce qui ferait changer d'avis

- Un agent qui n'a pas à manipuler de secret : `create_trigger` pourrait ne créer que des déclencheurs
  `run_completed` et `object_created`, le webhook restant un geste de la console.
