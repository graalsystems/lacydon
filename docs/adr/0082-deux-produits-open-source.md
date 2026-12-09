# ADR 0082 — graal édite deux produits open source : la Data Platform et l'Agentic Platform

**Date** : 2026-10-19 · **Statut** : acceptée (décision de Vincent du 2026-10-19) · **Portée** :
`web/apps/site/**` (pages, documentation publique, `llms.txt`), `docs/strategie/`,
supports commerciaux publics · **Remplace** : la décision 10.1 de
`positionnement.md` §10 (licence propriétaire avec séquestre, ou
open-core) et le repli AGPL-3.0 du plan du 02/10 §13

## Contexte

Jusqu'au 19/10, le site présentait **une** plateforme data & IA, dont les agents IA n'étaient
qu'une fonction (le serveur MCP). Le plan du 02/10 décrivait pourtant deux produits — graal pour la
donnée, Choregos pour la gouvernance des agents — « qui partagent l'identité (Keycloak), l'audit et
les conventions d'installation, sans fusion de code » (§7), et une trajectoire open source décidée le
02/10 (§13), dont la licence restait ouverte.

Le 19/10, Vincent a relu `https://graal.systems/` et tranché, en cinq points : le site « décrit trop
le produit Temporal sur certains aspects » ; le schéma de la home « ne décrit pas une plateforme
agentique et IA complète » ; la capture de la console n'est pas à jour ; `console.graal.systems` ne
répond pas ; et « graal.systems édite deux produits : data platform et agentic platform,
indépendantes mais complémentaires, les deux open source en Apache 2.0 ». Il a ajouté : un lien pour
se connecter à la plateforme, des menus qui ne soient pas à la fois un lien et un sous-menu, et des
pages « graal vs Databricks », « graal vs Cloudera »… sous le menu de la plateforme.

## Décision

1. **Deux produits, une marque.** graal (GRAAL.SYSTEMS SAS) édite :
   - **graal Data Platform** — de la source au modèle en production : connecteurs, pipelines
     low-code exportés en code, orchestration et calcul, lakehouse et SQL, notebooks, ML et IA
     générative, gouvernance, et un serveur MCP qui la rend pilotable par des agents ;
   - **graal Agentic Platform** — des agents IA qui font avancer les processus de l'entreprise
     sous des garanties mesurées : workflows d'agents et de personnes, n'importe quel agent,
     garanties qui refusent, validation humaine ré-authentifiée, bac à sable et budget par run,
     catalogue d'outils, preuves et audit.
2. **Indépendants** : chacun s'installe, s'utilise et s'achète seul. **Complémentaires** : les agents
   de l'Agentic Platform pilotent la Data Platform par son serveur MCP, sous un compte de service
   limité à un projet ; un changement de données proposé par un agent passe par un workflow gouverné
   avant d'être appliqué ; les deux partagent le SSO de l'entreprise et les mêmes conventions
   d'audit et d'installation.
3. **Les deux sont open source, sous licence Apache 2.0.** Le site le dit sur la home, les pages
   produit, les tarifs et la FAQ.
4. **Conséquence commerciale** : il n'y a plus de « licence ». Ce qui se vend : le pilote de
   8 semaines, l'**abonnement éditeur** (support, correctifs de sécurité, mises à jour qualifiées,
   images signées), au vCPU, utilisateurs illimités, et les Services graal. **Le prix reste une
   hypothèse** (règle 3 du site) : l'abonnement remplace la licence mot pour mot, sans montant, et
   attend la validation de Vincent (§ Ce qui reste ouvert).
5. **Le site** suit, dans la même passe : menu « Produits » (les deux produits et leurs pages, puis
   une rangée de comparatifs), menus déroulants qui ne sont plus des liens, encart « Agents IA »
   retiré du méga-menu, page `/agentic-platform`, pages `/comparison/<concurrent>`, lien
   « Se connecter » vers `https://app.graal.systems`, héros et schéma de la home montrant les deux
   produits, et la démonstration « un nœud échoue, le pipeline se relève » — calquée sur la home de
   Temporal (code en onglets de langages, chronologie d'événements, nouvelle tentative) — remplacée
   par celle d'un changement de données porté par un agent et gouverné de bout en bout.
6. **Le site ne nomme ni Choregos, ni la Varga Foundation, ni Temporal.** « Choregos » est une marque
   de la Varga Foundation ([`TRADEMARK.md`](https://github.com/VargaFoundation/choregos/blob/main/docs/TRADEMARK.md)) ;
   relier publiquement l'Agentic Platform à ce nom est une décision de Vincent, pas un effet de bord
   d'une passe de contenu. L'exploitant historique reste absent (D1, ADR 0023).
   **Décidé le 2026-11-05 (Vincent)** : le nom public reste **« graal Agentic Platform »**, sous la seule marque graal ;
   pas de marque séparée, pas de « construite sur Choregos ». Choregos reste un nom interne (dépôt, code) :
   `web/apps/site/scripts/check-banned-terms.mjs` continue de le refuser sur le site. La licence Apache 2.0 de Choregos
   impose son `NOTICE` dans la distribution, pas son nom dans le discours.
7. **Le registre des écarts s'étend** : famille **F11** (Agentic Platform, état mesuré dans le dépôt
   Choregos) et famille **F12** (open source et distribution). D4 s'applique aux deux produits :
   chaque fonction affichée a sa ligne.

## Ce qui reste ouvert (actions de Vincent)

| # | Point | Pourquoi c'est à Vincent |
|---|---|---|
| 1 | **Publier le code de la Data Platform** : dépôt public, `LICENSE` Apache 2.0 et `NOTICE`, audit des licences des dépendances, historique neuf sans `docs/securite/`, `docs/revue/`, `docs/handoff/` ni la configuration propre à l'exploitant. Au 19/10, le dépôt est **privé** et sans fichier de licence | Acte juridique (titulaire des droits) |
| 2 | ~~**Nom public de l'Agentic Platform**~~ — **tranché le 2026-11-05** : « graal Agentic Platform », sous la marque graal (§6) | — |
| 3 | **L'abonnement** : unité (vCPU des deux produits ?), paliers, ce que comprend le support | Grille de prix (décision 10.3, toujours ouverte) |
| 4 | **La décision d'architecture du 23/10** (plan §13 : deux produits reliés par des contrats, ou un socle unique) | Elle ne change pas la présentation en deux produits ; elle change ce que le registre mesure |

## Conséquences

- `positionnement.md` gagne un §0 « Les deux produits » (noms,
  promesses, capacités, complémentarité, licence, offre) qui fait foi pour le site ; §6, §7.3 et
  §10.1 sont mis à jour.
- `registre-des-ecarts.md` : familles F11 et F12.
- `web/apps/site/CLAUDE.md` : carte du site, règles (deux produits, lien de connexion, hôte de la
  console, vocabulaire à éviter).
- La console de production est servie sur `app.graal.systems` (`deploy/graal/values-prod.yaml`) :
  les cadres de capture du site et la documentation n'affichent plus `console.graal.systems`, un nom
  qu'aucun VirtualServer ne sert.

## Ce qui ferait changer d'avis

- Un avis juridique contraire sur la publication (titularité des droits, licences des dépendances) :
  le site reviendrait à « open source » sans nommer la licence, le temps de lever le point.
- Un acheteur qui demande le code d'une plateforme annoncée « open source » avant sa publication :
  c'est le même risque que celui de D4, et la même réponse — publier, ou retirer la mention.
