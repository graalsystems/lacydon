# ADR 0043 — La recherche globale revient : PostgreSQL plein texte sur les tables sources, chaque résultat filtré par son droit de lecture

**Date** : 2026-10-10 · **Statut** : acceptée (lot L03 du programme « graal complet », demande de Vincent du
2026-10-10 : « plus de trous fonctionnels ni de 501 ») · **Portée** : `backend/app` (`SearchManager`,
`R2dbcSearchOperationAdapterImpl`, `DisabledAdapters`), `web/apps/mcp` (outil `search`), `web/apps/console`
(recherche globale) · **Amende** l'[ADR 0026](0026-retrait-de-l-outil-search.md), dont elle remplit les
conditions de retour.

## Contexte

`GET /search` répondait 501 `feature_disabled` depuis l'import S0 : son seul moteur était Elasticsearch,
hors périmètre. L'ADR 0026 a retiré l'outil MCP `search` et fixé cinq conditions de retour, parce que
l'ancien `ResultManager.enrich` relisait chaque résultat par un dépôt nu, sans droit, et rendait aussi des
secrets, des identités et des utilisateurs.

## Décision

1. **Moteur** : PostgreSQL, sur les **tables sources**, sans index séparé. Une requête `union all` lit,
   dans le locataire, `s_system.project`, `job`, `workflow`, `infrastructure`, `endpoint` et
   `s_meta.layer` (catalogue), `database`, `table`. Pertinence :
   `to_tsvector('simple', nom || ' ' || description) @@ to_tsquery('simple', 'mot1:* & mot2:*')`, classé par
   `ts_rank`, plus un `ILIKE` sur le nom pour une sous-chaîne au milieu d'un mot. Dictionnaire `simple` :
   pas de racinisation, les noms techniques et les deux langues de la console sont traités pareil.
   Ce qui est supprimé n'est plus trouvé ; il n'y a rien à réindexer (`indexAll`, `save`, `update`,
   `delete` du port ne font plus rien).
2. **Droit, par résultat** (condition 1) : le dépôt rend au plus 200 candidats ; le domaine relit chacun
   sous les scopes de la route `GET` de son type — projet `/project/read` ; job `/project/read` du
   projet ou `/job/read` ; workflow `/workflow/read` ; infrastructure `/infrastructure/read` ; endpoint
   `/endpoint/read` du projet ou de l'endpoint ; catalogue, base, table `/catalog/read` du catalogue. Un
   résultat refusé est **retiré**. Au plus 50 résultats, dans l'ordre de pertinence.
3. **Types** (condition 2) : les huit ci-dessus, et eux seuls (`SearchHit.TYPES`). Aucune branche ne lit
   `secret`, `identity` ni `user` ; un test le vérifie sur le texte SQL, un autre en base.
4. **Résultat** : `Result{type, result}` du contrat, inchangé ; `result` est un **résumé** (`id`, `name`,
   `description`, et `project_id` / `layer_id` / `database_id` pour construire le lien), pas l'objet
   complet. Le contrat ne change pas (`Result.result` est un objet libre).
5. **Entrée hostile** : le terme n'entre jamais dans le texte SQL. Les mots sont réduits à
   `[\p{L}\p{N}_]+` (8 au plus) avant de former le `tsquery`, lié en paramètre ; le motif `ILIKE` échappe
   `%`, `_` et `\`. Terme vide : 400 `MISSING_PARAMETER` ; plus de 200 caractères : 400.
6. **Outil MCP** : `search` revient (condition 5) ; le compte de l'ADR 0022 et de ses suites gagne un
   outil en lecture.

## Conséquences

- Preuve (condition 4) : `SearchContextTest`, dans le vrai contexte : l'administrateur trouve les huit
  types et jamais un secret ni une identité portant le terme ; un lecteur d'un projet ne voit que ce
  projet et ses jobs, pas le projet voisin, même quand le terme n'est que dans la description ; une
  utilisatrice sans affectation ne voit rien ; un locataire ne voit rien d'un autre ; métacaractères
  pris littéralement.
- Coût : un balayage séquentiel des huit tables du locataire par requête, sans index. Suffisant à
  l'échelle d'un locataire (quelques milliers d'objets). Au-delà, des index GIN d'expression sur les
  mêmes `to_tsvector` s'ajoutent par un changelog, sans changer le code.
- Un objet dont le droit est porté par une affectation de groupe est vu par les membres du groupe :
  c'est `hasAnyPermissions`, le même chemin que les routes.

## Ce qui ferait changer d'avis

- Un besoin de recherche dans le CONTENU (fichiers, cellules de notebook, colonnes de tables) : c'est un
  autre index, à décider avec le RAG de l'ADR 0035, pas une extension de celui-ci.
- Une volumétrie où le balayage dépasse 200 ms : index GIN d'abord, moteur externe jamais sans réécrire
  les conditions de l'ADR 0026.
