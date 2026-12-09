# ADR 0122 — Marque blanche avant la connexion, et logo téléversé servi par la console

**Date** : 2026-11-17 · **Statut** : proposée · **Portée** : backend (système, sécurité, contrat additif),
console (connexion, titre, favicon, marque blanche) · **Complète** : F9.11 (marque blanche, domaine personnalisé).

## Contexte

Sur le domaine personnalisé d'un locataire (`data.client.com`), un visiteur voyait la marque graal jusqu'à sa
connexion : la marque ne se lisait que par `GET /style`, qui exige un jeton. Deuxième constat : la CSP de la
console (`img-src 'self' data: blob:`, `http-default.conf.template`) bloque toute `logo_url` d'un autre hôte, donc
le logo ne s'affichait dans aucun environnement déployé (le test e2e passait avec un logo `https://cdn…` servi par
Playwright, hors CSP). Enfin `index.html` figeait `<title>graal</title>`.

## Décision

1. **La CSP ne bouge pas.** Le logo devient une donnée de graal : `PUT /style/logo` (corps = l'image, PNG ou SVG,
   256 Kio au plus, administrateur du locataire) et `DELETE /style/logo`, stockés dans `s_system.style_logo`
   (octets, type, SHA-256). Table à part : `GET /style` ne grossit pas.
2. **Servi à même origine** : `GET /api/v1/brand/{locataire}/logo`, public (clé = identifiant du locataire, donc le
   même chemin avant et après la connexion), `nosniff`, sa propre CSP (`default-src 'none'; sandbox`), `ETag` =
   SHA-256, `Cache-Control: public, max-age=300`. Sur un domaine personnalisé, le chart expose déjà `/api` : le
   chemin relatif passe la CSP.
3. **Validation stricte** (`LogoValidator`) : PNG = signature, IHDR, côtés ≤ 2048 px ; SVG = XML bien formé SANS
   DOCTYPE (XXE, billion laughs), racine `svg` en espace de noms SVG, ni `script`, `foreignObject`, `image`,
   `animate*`, `style` à `@import` ou `url()` externe, ni attribut `on*`, ni `href` hors `#fragment`, ni instruction
   de traitement. Un SVG refusé est un `400 STYLE_INVALID` qui dit pourquoi ; rien n'est écrit.
4. **`logo_url`** accepte une URL https (compatibilité) OU le chemin du logo DU locataire ; le chemin d'un autre
   locataire est refusé. Le téléversement pose `logo_url = /api/v1/brand/<id>/logo?v=<sha16>` (le `v` casse le cache).
5. **Avant la connexion** : `GET /domains/{hôte}` gagne un objet `brand` additif (`brand_name`, `primary_color`,
   `logo_url`), omis s'il est vide. Une URL externe n'y figure jamais ; aucune autre clé de `metadata`
   (`login_theme`, clés legacy) ne sort.
6. **Console** : `main.tsx` lit la marque de l'hôte AVANT le premier rendu (borné à 2,5 s, toute panne laisse la
   marque graal) et pose couleur, `document.title` et favicon ; la page de connexion montre logo et nom du locataire.
   `brandingOf` n'affiche un logo que de même origine. Le thème du favicon ne remplace plus celui d'une marque.

## Conséquences

- Un `logo_url` https posé avant ce changement n'est plus affiché (il ne l'était déjà pas sous CSP) ; il reste
  accepté pour ne pas casser un PATCH existant, et l'écran invite à téléverser.
- Le lookup public expose nom, couleur et logo d'un locataire à quiconque connaît son domaine : c'est le but, et
  ce sont des données de marque, non sensibles.
- Un SVG de locataire est servi depuis l'origine de la console : d'où le `sandbox` + `default-src 'none'` de la
  réponse et la liste blanche ci-dessus ; un `<img>` n'exécute de toute façon pas les scripts d'un SVG.

## Rejeté

- Élargir `img-src` : ouvre la console à tout hôte choisi par un administrateur de locataire.
- Logo en base64 dans `metadata` : alourdit `GET /style` et le JSON Patch.
- Thème Keycloak par locataire, thèmes complets à l'exécution : hors périmètre (le thème de connexion Keycloak reste
  `login_theme`).

## Non vérifié

Rendu réel sur un domaine personnalisé déployé (chart, certificat) ; parcours Playwright de la page
de connexion de marque (voir la PR).
