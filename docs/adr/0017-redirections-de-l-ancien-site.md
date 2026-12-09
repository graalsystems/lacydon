# ADR 0017 — Les redirections de l'ancien site vivent dans le code du site, pas dans l'ingress

**Date** : 2026-09-27 · **Statut** : acceptée · **Portée** : `web/apps/site/src/legacy-redirects.mjs`,
`web/apps/site/astro.config.mjs`, `web/apps/site/scripts/gen-nginx-redirects.mjs`, le futur
`web/apps/site/docker/`

## Contexte

`graal.systems` garde le domaine de l'ancien site (WordPress, en ligne jusqu'en 2024). La Wayback
Machine en a archivé **80 adresses HTML**, dernière capture le 13/10/2024 : pages marketing, huit
pages secteur, huit articles de blog, une trentaine de pages de documentation, plus les archives
WordPress (auteurs, étiquettes, catégories) et deux offres d'emploi. Sans carte, elles partent
toutes en 404 le jour de la remise en ligne.

Trois mécanismes étaient possibles :

| Mécanisme | Ce qu'il donne | Ce qu'il coûte |
|---|---|---|
| `redirects` d'Astro | En sortie statique : une page HTML par entrée, avec `<meta http-equiv="refresh">`, un `<link rel="canonical">` et un `<a href>` | Pas un vrai 301. En revanche, les cibles deviennent des liens internes du `dist/` |
| `action.redirect` du `VirtualServer` | De vrais 301, côté ingress | ~40 routes préfixées dans un objet qui sert **aussi** l'API et la console sur le même hôte ([ADR 0006](0006-console-et-api-sur-un-seul-hote.md)) — deux préoccupations dans un même fichier |
| nginx de l'image du site | De vrais 301 **et** des 410 | Un fragment de configuration à maintenir |

Le fait qui a tranché : **`check-links.mjs` inspecte les `href` de tous les `dist/**/*.html`**.
Une redirection Astro émet un `<a href>` vers sa cible. Donc, si la carte passe par Astro, une
cible inexistante fait échouer `pnpm --filter site test` — au build, pas six mois plus tard en
production.

## Décision

**Une seule source, deux consommateurs.** `web/apps/site/src/legacy-redirects.mjs` exporte
`REDIRECTS` (61 entrées), `EXTERNAL_REDIRECTS` (1) et `GONE` (17).

1. `astro.config.mjs` étale `REDIRECTS` dans sa clé `redirects`. **Ce n'est pas le mécanisme de
   production : c'est le contrôle.** Et c'est aussi un repli qui fonctionne si l'ingress n'est pas
   encore câblé le jour de la mise en ligne.
2. `scripts/gen-nginx-redirects.mjs` en dérive un bloc `map $uri` + `return 301` / `return 410`,
   destiné à l'image du site. La redirection appartient à l'image du site, comme la CSP de la
   console appartient à la sienne.

**La règle de routage** : *toute ancienne URL dont le sujet est masqué ou supprimé en v1 pointe
vers `/docs/perimetre`* — la page qui dit qu'il est absent — et jamais vers une page qui
laisserait croire à une continuité. Les neuf tutoriels et intégrations (Airflow, Jenkins, Azure
DevOps, Azure Data Factory, dbt, Dask, Beam, Debezium, migration Databricks) y atterrissent donc.
C'est « les dire absents est un argument ; les taire est un bug »
(`strategie/README.md`) appliqué au routage.

**410 et non 301** pour ce qui n'a pas de remplaçant : programme de certification, relations
investisseurs, page « coming soon », archives d'auteur, d'étiquette et de catégorie, offres
d'emploi, et la page secteur « marketing and sales » (qui ne correspond à aucun segment de l'ICP
et frôle l'anti-profil « BI pure »). Rediriger vers l'accueil une page qui n'existe plus ferait
croire à une continuité — et « certification » est un mot que le produit n'emploie pas.

**302 et non 301** pour `/login` → `https://app.graal.systems` : la console n'est pas déployée, et
un 301 se met en cache définitivement chez le visiteur. À repasser en 301 après la mise en service.

## Conséquences

- La couverture est **mesurable** : 80 chemins archivés, 80 couverts. Le contrôle se rejoue en
  comparant l'index CDX de la Wayback Machine aux clés des trois tables.
- Une cible renommée casse le build du site, pas la production. Vérifié en cassant volontairement
  une entrée : `check-links : 1 lien(s) interne(s) cassé(s)`.
- Le `dist/` passe de 59 à 120 pages HTML. C'est le coût assumé du repli meta-refresh.
- Les anciennes URL WordPress finissent **toutes** par `/` alors que le site est en
  `trailingSlash: 'never'` : les clés de la `map` nginx sont des expressions régulières qui
  acceptent les deux formes. `/tos`, `/privacy` et `/login` sont nues et figurent explicitement.
- Tant que l'image du site n'existe pas (hors périmètre de ce chantier), seul le repli
  meta-refresh est actif.

## Ce qui ferait changer d'avis

- **Un chart dédié au site avec son propre `VirtualServer`** : les 301 pourraient alors vivre dans
  l'ingress sans mélanger les préoccupations de l'API et de la console. Le fragment nginx resterait
  toutefois le seul moyen d'émettre un 410.
- **Une mesure d'audience montrant que la queue longue de l'ancien site est nulle** : on pourrait
  alors réduire la carte aux dix adresses qui comptent et laisser le reste tomber sur `/404`.

## Avenant du 2026-09-28 — refonte du site (lot B7)

La refonte du site (décisions D1 à D6 du 2026-09-28, ADR 0023 et 0024) crée des pages qui
n'existaient pas quand la carte a été établie. Sept cibles sont reciblées, une entrée est retirée ;
la couverture reste de 80 chemins sur 80.

| Ancienne URL | Avant | Après | Pourquoi |
|---|---|---|---|
| `/careers` | `/` | *(retirée de `REDIRECTS`)* | La page `/careers` existe. Une clé de `REDIRECTS` qui est aussi une page provoque une collision de routes Astro, et nginx poserait le 301 avant `location /` : la vraie page deviendrait inatteignable |
| `/founders` | `/legal-notice` | `/company` | La page Entreprise porte l'histoire et les dirigeants (D3) |
| `/trust-center` | `/security` | `/trust` | Le centre de confiance existe (hub `/trust`) |
| `/projects/healthcare` | `/sectors` | `/sectors/health` | Une page par secteur |
| `/projects/financial-services` | `/sectors` | `/sectors/insurance` | Id. |
| `/projects/defense` | `/sectors` | `/sectors/industry-defense` | Id. |
| `/projects/manufacturing` | `/sectors` | `/sectors/industry-defense` | Id. |
| `/projects/government` | `/sectors` | `/sectors/public-sector` | Id. |

`/projects/gdpr` (→ `/sovereignty`) et `/projects/cybersecurity` (→ `/security`) ne changent pas.
Contrôle : `pnpm -C web --filter site test` (les cibles sont vérifiées par `check-links.mjs`).
