# ADR 0024 — Direction artistique « Graphite » : un thème unique, Geist, sombre par défaut

**Date** : 2026-09-28 · **Statut** : acceptée · **Portée** : `web/packages/tokens/**`, thème de la console
(`web/apps/console/src/theme/**`), `web/apps/site`, `web/tools/keycloak-theme/**`, `deploy/keycloak/theme/**`

## Contexte

Trois directions coexistaient depuis J1 : `or` (A), `ultraviolet` (B) et `signal` (C). `or` s'est
imposée par défaut. `DEFAULT_THEME = 'or'` date du premier commit (24/09), et le titre « Design (validé en
J2) » de `docs/plan-relance.md` a été écrit en J1. Aucune fiche ne consigne d'arbitrage, et la console
proposait encore les trois directions à ses utilisateurs.

Le 28/09, Vincent a jugé la direction « très Claude », vieillotte : la police ne fait pas tech, et les
tons marron et or ne vont pas à une entreprise d'IA. Le benchmark du même jour (29 sites relevés dans
leur HTML et leur CSS) l'a mesuré :

- le fond clair `#FBFAF7` est à ΔE 0,4 de l'ivoire d'Anthropic `#faf9f5`, donc indiscernable ;
- l'or `#EDB345` est à ΔE 2,5 de son « pencil » `#f0ac54` ;
- les titres en Instrument Serif tiennent le rôle de l'Anthropic Serif ;
- le thème Keycloak nommait ses polices sans les livrer : la page de connexion s'affichait en Georgia.

Trois directions ont été proposées : Cyanotype (encre bleue, plan d'ingénieur), Graphite (console
d'opérateur) et Nuit polaire (périmètre souverain). **Vincent a choisi Graphite.**

## Décision

1. **Un seul thème de marque, `graal`**, en deux modes, **sombre par défaut**. Le mécanisme `data-theme`
   est conservé pour la marque blanche par tenant. Les thèmes `or`, `ultraviolet` et `signal` sont
   retirés (ils restent dans l'historique git), et la console ne propose plus que clair, sombre ou
   système.
2. **Palette Graphite.** Contrastes calculés le 2026-09-28 :

   | Rôle | Sombre | Clair | Contraste sur le fond (sombre / clair) |
   |---|---|---|---|
   | Fond | `#09090B` | `#FAFAFA` | — |
   | Texte courant | `#EDEDEF` | `#0B0B0D` | 17,0 / 18,8 |
   | Boutons principaux | monochromes | monochromes | — |
   | `signal` chartreuse | `#C5F23E` | aplat `#C5F23E` ; texte `#4B6E00` | 15,3 / 5,7 |
   | `agent` violet | `#A78BFA` | `#6D3FE6` | 7,3 / 5,7 |

   - Les boutons principaux sont blancs en sombre et noirs en clair.
   - `signal` est une **nouvelle famille de tokens**. Il sert au direct, au focus (`ring`), à la
     sélection et au sigle du logo.
   - `agent` reste réservé aux agents IA.
   - Warning reste **orange** (`#FF9F43` / `#B04A00`) et ne se confond jamais avec `signal`.
3. **Typographie** : Geist Variable pour les titres, le corps et l'interface, Geist Mono Variable pour
   le code, les identifiants et les chiffres (`@fontsource-variable/geist` et `geist-mono` 5.3.0,
   OFL-1.1, auto-hébergées). Inter, JetBrains Mono et Instrument Serif sont retirées. Il n'y a plus de
   serif nulle part.
4. **Motifs propres à graal** :
   - le sigle en signal ;
   - le flux d'appels d'outils MCP en mono, toujours marqué « Agent » (glyphe **et** libellé) ;
   - le point « en direct » ;
   - des bordures de 1 px et aucune ombre en sombre ;
   - pas de dégradé violet, pas de lueur, pas de 3D.

## Conséquences

- **Tokens** : `tokens.css`, `themes.ts`, `fonts.css`, `base.css` et les favicons changent.
  `contrast.test.ts` gagne un test qui vérifie que chaque token sombre est redéfini en clair. Il ferme
  l'héritage silencieux d'un token oublié.
- **Console** : `theme-provider.tsx`, le menu utilisateur, la palette ⌘K et les pages de connexion
  changent, ainsi que les e2e qui bouclaient sur trois thèmes.
- **Site** : les `'or'` écrits en dur disparaissent, les 36 `font-serif` sont remplacés, et la liste
  blanche de `copy-screenshots.mjs` passe à `graal-*`.
- **Keycloak** : couleurs Graphite, woff2 livrés dans le thème et montés par le chart.
- **Captures** : celles du design lab, des routes et de la connexion sont regénérées ; celles de
  l'ancienne direction sont supprimées.
- **Risque** : la recette ressemble à celle de Vercel et de Linear. Les motifs du point 4 sont ce qui
  l'en distingue ; ils sont à tenir sur chaque écran.

## Ce qui ferait changer d'avis

- Le retour de Vincent au point de contrôle (home du site, captures de la console et de la connexion).
- Un défaut de lisibilité de Geist dans les tableaux de la console à 13 px.
- Un client en marque blanche qui exige un mode clair par défaut : `data-theme` le permet sans rouvrir
  cette fiche.
