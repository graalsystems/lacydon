# ADR 0026 — L'outil MCP `search` est retiré : douze outils, tant que la recherche ne filtre pas par droit

**Date** : 2026-09-29 · **Statut** : acceptée (recommandation validée par Vincent, règle « pérenne et
fiable ») · **Portée** : `web/apps/mcp/` · amende l'[ADR 0012](0012-treize-outils-mcp.md) · le compte est depuis porté par l'[ADR 0022](0022-catalogue-mcp-etendu.md) (50 outils, `search` toujours exclu ; §5 des conditions de retour : la fiche de retour ajuste ce compte)

## Contexte

L'ADR 0012 a fixé le serveur MCP à **treize** outils, dont `search` → `GET /search` (`search`). Depuis
le premier branchement contre le vrai `graal-api`, cet outil n'a jamais rendu un résultat : l'opération
répond **501 `feature_disabled`** (« La fonction « search » n'est pas activée sur cette installation »,
remesuré le 2026-09-29 avec les seuls droits d'`agent-mcp`). La suite live stricte le compte donc en
rouge à chaque passage (chantier R2.5b).

La question n'était pas « comment le rallumer », mais « peut-on le rallumer ». La lecture du code
répond non, en l'état :

1. **`ResultManager.enrich(tenant, id, type)`** (`backend/app/…/system/domain/ResultManager.java`)
   relit chaque résultat **directement par les dépôts** (`*RepositoryAdapter.find*ById`), sans passer
   par les gestionnaires qui portent le RBAC, et **sans aucun appel à `rbacService.hasPermission`**.
2. Les types enrichis comprennent **`secret`**, **`identity`** et **`user`**, à côté de `project`,
   `job`, `bucket`, etc.

Réactiver `/search` tel quel, c'est donc rendre à tout porteur d'un jeton du locataire — un agent
compris — le nom et les métadonnées d'objets qu'il n'a pas le droit de lire, secrets et identités
inclus : une **fuite intra-locataire**. Et la découverte que `search` devait servir est déjà couverte,
sous RBAC, par `list_projects`, `list_jobs` et `list_catalog`.

## Décision

1. **L'outil `search` est retiré du serveur MCP.** Le serveur expose **12 outils : 8 en lecture,
   4 en écriture**, toujours aucun qui supprime (ADR 0012 §2, inchangée). Le compte est exécutable :
   `READ_TOOL_COUNT` = 8, `TOOL_COUNT` = 12, vérifiés par `test/contract.test.ts`.
2. **L'API ne bouge pas.** `GET /search` reste au contrat (`merged.yaml`) et continue de répondre
   **501 `feature_disabled`** — règle 2 du dépôt : une fonction coupée répond 501, jamais 404. Aucune
   ligne du backend de recherche n'est modifiée par cette fiche.
3. **On retire plutôt qu'on masque.** Un outil qui répond toujours 501 coûte un aller-retour à chaque
   agent qui l'essaie, et un rouge permanent dans la suite live : il apprend aux lecteurs à ignorer le
   rouge. Le chiffre annoncé (site, discours, runbook) suit : **12**.

## Conséquences

- `web/apps/mcp` : outil, tests (contrat, découverte, live, live-strict), `scripts/exercise.ts`,
  `README.md`, `CLAUDE.md`, `package.json` passent à 12. Le faux `graal-api` des tests répond 501 sur
  `/search`, comme le vrai. La preuve « un 501 n'est jamais un vert » de `live-strict.test.ts` porte
  désormais sur `list_jobs`.
- Le site public (`/ai-agents`, `/docs/mcp`, FR et EN) écrit **douze outils, huit en lecture**, sans
  autre changement de discours.
- `dev/seed/preflight.sh` et `docs/handoff/lundi-runbook.md` disent 12 (chiffre à dire à l'oral).
- Un agent qui cherchait « par nom » passe par `list_projects` puis `list_jobs` / `list_catalog` :
  plus d'appels, tous filtrés par le RBAC de `graal-api`.

## Conditions de retour

`search` ne revient au serveur MCP — et `GET /search` ne sort du 501 — qu'avec **toutes** les
conditions suivantes, vérifiées par un test :

1. **Filtrage RBAC par résultat** : chaque résultat est relu sous le droit de lecture de son type
   (`rbacService.hasPermission(tenant, objet, <TYPE>_READ)`), et un résultat refusé est **retiré**,
   pas masqué ni rendu avec un champ vide. Jamais d'enrichissement par un dépôt nu.
2. **Types autorisés limités** à `project`, `job`, `workflow`, `infrastructure` et `catalogue`
   (couches, bases, tables). **Jamais** `secret`, `identity` ni `user` — ni dans l'index, ni dans
   l'enrichissement, ni en option.
3. **Recherche Postgres sur les tables sources**, sans index séparé à maintenir (pas de moteur externe,
   pas de table de résultats dénormalisée) : ce qui n'existe plus ne peut pas être trouvé.
4. **Un test d'isolation** : deux utilisateurs (ou un utilisateur et une Application) du même
   locataire, des objets visibles de l'un seulement ; la recherche de l'autre ne les rend pas, et
   un `secret`, une `identity` ou un `user` n'apparaît jamais, quel que soit le terme cherché.
5. Le retour se fait par **une nouvelle fiche** qui amende celle-ci et remet le compte à 13 — le
   compte reste exécutable (`test/contract.test.ts`).

## Ce qui ferait changer d'avis

- Une recherche qui satisfait les cinq conditions ci-dessus : l'outil revient, c'est le cas prévu.
- Un besoin d'agent que `list_projects` / `list_jobs` / `list_catalog` ne couvrent pas, mesuré sur
  un vrai scénario : il se traite d'abord par un outil de liste filtré, pas par une recherche
  transverse.

## Voir aussi

[ADR 0012](0012-treize-outils-mcp.md) · `web/apps/mcp/CLAUDE.md` ·
[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md)
