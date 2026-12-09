# ADR 0124 — La doc publique vit dans le dépôt du produit, et n'est publiée que sur graal.systems

**Date** : 2026-11-27 · **Statut** : acceptée (décision de Vincent du 2026-11-27 : « la doc ne devrait
être que sur le site principal », pour tous les produits de graal) · **Portée** : `docs/site/` (nouveau),
dépôt du site `graalsystems/graal-systems-website` (robot `docs-sync`)

## Contexte

graal édite plusieurs produits — graal Data Platform (ce dépôt, Lacydon) et graal Agentic Platform
(Tranibor, autre dépôt) — et en éditera d'autres. Leur documentation publique se lit sur
graal.systems/docs. Jusqu'ici, celle de la Data Platform était rédigée **dans le dépôt du site**
(`src/content/docs/docs/data-platform/**`), loin du code qu'elle décrit ; celle de l'Agentic Platform
venait de son dépôt, recopiée à la main ; et l'Agentic Platform en publiait une seconde copie ailleurs.

## Décision

1. **La doc publique d'un produit vit dans le dépôt du produit**, dans `docs/site/`. Pour la Data
   Platform : `docs/site/fr/`, `docs/site/en/` (pages Starlight, même nom de fichier dans les deux
   langues) et `docs/site/sidebar.json` (la barre latérale), décrits dans `docs/site/README.md`.
2. **Elle n'est publiée que sur graal.systems**, sous `/docs/<produit>`, par le dépôt du site.
3. **Le transport est automatique.** Le robot `docs-sync` du dépôt du site recopie `docs/site/` à
   l'étiquette de la dernière release du produit — ou, tant que le produit n'a pas de release, au
   dernier commit de sa branche principale — vérifie le site et ouvre une PR. Il lit ce dépôt, privé,
   avec un jeton en lecture seule.
4. Les pages de l'**offre** (éditions, exemples) restent rédigées par le site : `sidebar.json` les cite
   avec `"site": true`.

## Conséquences

- Une correction de la doc se fait ici, dans la PR qui change le comportement qu'elle décrit.
- Une page ajoutée ici sans son miroir anglais, ou une entrée de `sidebar.json` sans page, bloque la PR
  du robot (contrôle de `scripts/sync-product-docs.mjs` du site), pas la production.
- La première étiquette de release de la Data Platform fera passer le robot de la branche aux
  étiquettes, et ouvrira les versions archivées de la doc.
