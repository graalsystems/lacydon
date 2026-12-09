# ADR 0011 — Le formulaire de contact du site part en mailto tant que `/api/contact` n'existe pas

- **Statut** : acceptée
- **Date** : 2026-09-24
- **Décideur** : agent `site` (chantier `web/apps/site`), à revoir par Vincent quand l'API existe
- **Périmètre** : `web/apps/site` (page `/demo`, section « Demander une démo »)

## Contexte

Le plan de relance (`docs/plan-relance.md` §6) demande un formulaire `POST /api/contact` → `POST
/tickets`, protégé par ALTCHA (auto-hébergé, pas de reCAPTCHA — souveraineté, P10), avec un repli
`mailto:` qui fonctionne dès aujourd'hui.

Au 24/09/2026, **rien n'a jamais démarré côté backend** (`docs/handoff/J2.md` §5 : « aucun contexte
Spring complet, aucune connexion base »). Il n'existe ni endpoint `/tickets`, ni service ALTCHA
déployé, ni adaptateur SSR pour `web/apps/site` (le site est construit en sortie **statique**,
`astro.config.mjs` ne déclare aucun `adapter`). Ajouter une route serveur
`src/pages/api/contact.ts` avec `export const prerender = false` ferait **échouer le build**
(Astro refuse le rendu à la demande sans adaptateur configuré) — ce n'est donc pas une option
« sans risque » qu'on pourrait laisser en place non branchée.

## Décision

1. Le formulaire de la page `/demo#contact` est un `<form>` HTML **fonctionnel dès aujourd'hui** :
   `action="mailto:contact@graal.systems" method="post" enctype="text/plain"`. Aucune requête
   réseau, aucun JavaScript requis, aucun service tiers. C'est le repli explicitement demandé par
   le plan, promu en chemin principal puisque le chemin cible n'existe pas encore.
2. Le chemin cible (`POST /api/contact` → `POST /tickets`, ALTCHA) est **documenté** dans un
   élément `<details>` sous le formulaire, sur la page elle-même, dans les deux langues — pas
   caché, pas simulé : le texte dit explicitement que l'API n'existe pas encore et que ce
   formulaire ne l'appelle pas.
3. Aucun envoi n'est simulé comme réussi. Il n'y a pas de message « votre demande a été envoyée »
   côté site : le clic ouvre le client de messagerie de l'utilisateur, point auquel le site n'a
   plus la main.

## Conséquences

- Quand le backend expose `/tickets` et qu'un adaptateur SSR (ou une fonction séparée) est choisi
  pour `web/apps/site`, remplacer ce formulaire par un vrai appel `POST /api/contact` avec un
  défi ALTCHA, en gardant le lien `mailto:` en repli (ex. si le JS est désactivé ou si l'appel
  échoue).
- `docs/strategie/perimetre-v1.md` §8 « Divers » classe déjà les tickets en **Garder** (« sert le
  formulaire de contact du site ») : cette ADR ne change pas le périmètre produit, seulement le
  séquencement de la livraison du site par rapport au backend.
- La page `/privacy` (et sa traduction) explique ce choix à l'utilisateur : les données du
  formulaire partent directement de son appareil vers l'adresse e-mail, sans transiter par un
  serveur du site.

## Mise à jour du 2026-10-06 — le chemin cible existe (SEC-8)

Le backend sert désormais l'ouverture d'un ticket sans compte, protégée par ALTCHA auto-hébergé
(`GET /api/v1/tickets/challenge`, `POST /api/v1/tickets?challenge=…`, branche `feat/altcha`). Le site
reste statique : ce n'est pas une route `/api/contact` d'Astro, ce sont ces deux chemins de graal-api,
servis sur l'**hôte du site** par son VirtualServer (CSP `connect-src 'self'`, aucun CORS).

1. Avec JavaScript, le formulaire de `/demo#contact` résout le défi dans le navigateur (widget `altcha`,
   construit dans notre bundle, worker SHA-256 en fichier) et ouvre un ticket « issue ». Le succès est
   affiché ; rien n'est simulé.
2. Le `mailto:` reste le **repli** demandé par la décision d'origine : sans JavaScript, ou si le défi ou
   l'envoi échoue (API absente, 501, réseau), le formulaire le dit et redevient le `mailto:`.
3. `/privacy` (FR et EN) décrit le nouveau circuit : demande enregistrée sur nos serveurs, calcul
   anti-robot fait sur l'appareil, sans service tiers ni cookie.
