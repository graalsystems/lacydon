# Documentation publique de graal Data Platform

Ce dossier est la **source** de la documentation publique de graal Data Platform, publiée sur
<https://graal.systems/docs/data-platform> (et `/en/docs/data-platform`). Elle n'est publiée nulle part
ailleurs ([ADR 0124](../adr/0124-la-doc-publique-vit-dans-le-depot-du-produit.md)).

## Comment elle arrive sur graal.systems

Le robot `docs-sync` du dépôt du site (`graalsystems/graal-systems-website`,
`.github/workflows/docs-sync.yml`) vérifie chaque heure ce dossier : tant que la Data Platform n'a pas
de release (étiquette `vX.Y.Z`), il suit la branche `main` ; ensuite, il suivra l'étiquette de la
dernière release. Quand ce dossier a changé, il le recopie, vérifie le site (parité FR/EN, build,
liens) et ouvre une PR sur le site. **Une correction se fait ici**, jamais dans le dépôt du site.

## Ce que contient ce dossier

| Chemin | Rôle |
|---|---|
| `fr/<page>.md` | Une page en français, au format Starlight (front matter `title`, `description`) |
| `en/<page>.md` | La **même** page en anglais, **même nom de fichier** (l'adresse du site en dépend) |
| `sidebar.json` | La barre latérale : groupes et pages dans l'ordre, libellés FR et EN |

Règles, contrôlées par le robot avant toute PR :
- chaque page existe dans les deux langues, sous le même nom ;
- chaque page de `sidebar.json` existe, sauf celles marquées `"site": true` (`editions`, `examples` :
  l'offre de graal, rédigées par le site) ;
- un nom de fichier ne change pas : il fait l'adresse publique (`/docs/data-platform/<page>`).

Ajouter une page : le `.md` dans `fr/`, son miroir dans `en/`, et son entrée dans `sidebar.json`.
Les règles d'écriture du site s'appliquent (aucune affirmation de marché non sourcée, aucun nom
interdit) : voir le `CLAUDE.md` du dépôt du site.
