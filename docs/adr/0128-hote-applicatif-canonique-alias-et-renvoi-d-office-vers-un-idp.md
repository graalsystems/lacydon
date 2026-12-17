# ADR 0128 — Hôte applicatif canonique et alias ; renvoi d'office vers le fournisseur d'identité d'un locataire

**Date** : 2026-12-17 · **Statut** : proposée · **Portée** : charts `deploy/graal` et `deploy/keycloak`, backend
(réconciliation des realms, fournisseurs d'identité, contrat additif) · **Complète** : ADR 0006 (un seul hôte pour
la console et l'API), ADR 0034 (réconciliation du realm de la plateforme), F8.8 (fournisseurs d'identité, double
facteur), F9.11 (domaines personnalisés).

## Contexte

L'instance de production de Diametral change d'hôte : `app.graal.systems` devient `data.diametral.com`. Trois
obstacles, aucun visible au rendu :

1. **Les clients des machines ont l'ancien hôte en dur** : webhook Stripe (`/api/v1/stripe/webhook`), mandataire KDC
   (`/api/v1/kerberos/kdcproxy/…`), jetons d'API et CLI (`/api`), boîtiers de l'edge (`=/mqtt`, websocket), relais
   d'images des sites (`/v2/`). Couper l'ancien hôte les casse tous.
2. **Le certificat du nouvel hôte ne vient pas de cert-manager** : l'Issuer namespacé `graal-issuer` ne couvre que la
   zone `graal.systems`, et une règle d'admission de la plateforme hôte (Kyverno, Enforce) interdit au namespace de
   demander un certificat pour `*.diametral.com`. La plateforme l'émet et recopie le Secret dans le namespace.
3. **Les realms des locataires ne suivent pas** : `graal-ui` y est créé une fois, depuis
   `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`, et jamais repris. Le nouvel hôte y serait refusé (`invalid_redirect_uri`), et
   l'échange du code, fait par le navigateur (client public, PKCE), refusé par CORS faute d'origine web.

Diametral veut en outre que ses utilisateurs, une fois l'organisation saisie, arrivent DIRECTEMENT sur son SSO
d'entreprise (un Keycloak, OIDC) sans voir le formulaire du realm. Le produit savait déclarer un fournisseur
d'identité, pas en faire le passage obligé.

## Décision

1. **Un hôte canonique, des alias** (`api.ingress.host`, `api.ingress.aliases`, VirtualServer seulement). L'alias
   rend les MÊMES upstreams et routes que l'hôte canonique (`graal.appVsUpstreamsRoutes`), relais d'images compris,
   sauf `/` : un navigateur y est renvoyé en **301** vers l'hôte canonique, même chemin et même requête
   (`${request_uri}`). Les chemins des machines restent servis, sans redirection (un POST de Stripe ne suit pas un
   301). Le défi du relais d'images nomme l'hôte par lequel le site est venu (liste écrite, jamais l'en-tête brut).
2. **Certificat fourni pour l'hôte canonique** (`api.ingress.tls.secretName`) : le VirtualServer le lit, SANS bloc
   cert-manager. L'alias garde cert-manager et `graal-issuer` ; le premier reprend le Secret
   `graal-app-certificate-secret` de l'ancien hôte (pas de réémission). Le profil Ingress standard refuse ces deux
   réglages au rendu : il ne sait ni renvoyer une partie des chemins, ni soustraire un hôte aux annotations
   cert-manager de l'objet.
3. **Les URL de console** (`GRAAL_KEYCLOAK_UI_REDIRECT_URIS`) sont l'hôte canonique PUIS les alias ; le lien des
   courriels (`GRAAL_CONSOLE_URL`) et les URL données aux nouveaux boîtiers suivent l'hôte canonique ; l'adresse
   externe du pont YARN ne bouge pas.
4. **Convergence additive des realms** (`UiClientConsoleUrls`, dans la boucle de `KeycloakRealmSync`, leader seul,
   toutes les deux minutes) : sur `graal-ui` de chaque realm hors `master`, pour chaque URL de console, la
   redirection `<console>/*`, l'origine web, et le retour de déconnexion quand le client en tient une liste
   explicite (`+`, le défaut de Keycloak, suit déjà les redirections). Jamais de retrait (ancien hôte, domaine
   personnalisé, rappels du connecteur MCP), jamais de création, rien d'écrit quand le realm est conforme ; un
   client à `*` ou confidentiel n'est pas touché. Le rapprochement du realm `admin` depuis son export fait l'union
   avec ces URL : un chart Keycloak synchronisé après celui de graal ne les retire plus à chaque tour.
   `deploy/keycloak` gagne `urls.consoleAliases` (redirections, origines, déconnexion du realm `admin`).
5. **Renvoi d'office vers un fournisseur d'identité** : `metadata.auto_redirect` (`true`/`false`) d'un fournisseur
   OIDC, SAML ou social pose `defaultProvider` sur l'« Identity Provider Redirector » du flux `browser` du realm et
   du flux lié s'il est autre (celui du double facteur de graal, qui le recopie à chaque recréation). Un seul par
   locataire (400 nommé), posé AVANT l'écriture en base, retiré par `PATCH … false` ou la suppression du
   fournisseur. Jamais sur une fédération LDAP (pas de page de connexion à court-circuiter). `kc_idp_hint`
   l'emporte toujours : `kc_idp_hint=admin` garde la connexion de l'administrateur de la plateforme ; un
   `kc_idp_hint` vide rend le formulaire (accès de secours). Le réglage est une clé de `metadata` : le contrat
   reste additif, aucun champ ni route nouveaux.

## Conséquences

- Les valeurs par défaut rendent les mêmes octets qu'avant (aucun alias, aucun Secret fourni) : aucun redémarrage
  ni réémission pour les installations existantes. `deploy/check-charts.sh` (15e couche) rend les deux cas et les
  gardes.
- Au déploiement, les realms des locataires admettent le nouvel hôte au premier tour de la boucle (≤ 2 min après le
  démarrage du leader) ; tant que ce n'est pas fait, se connecter depuis le nouvel hôte échoue, depuis l'ancien non
  — mais l'ancien renvoie les navigateurs vers le nouveau : basculer le DNS du nouvel hôte APRÈS le déploiement.
- Le Certificate de cert-manager de l'ancien hôte reste la propriété du VirtualServer canonique (cert-manager ne
  supprime rien quand le bloc disparaît) et continue d'être renouvelé ; l'alias, qui veut le même nom, ne le
  réécrit pas (refus de réécrire un Certificate d'un autre propriétaire). Le supprimer à la main transfère la
  propriété sans réémission (le Secret reste valide pour le même nom).
- Avec le renvoi d'office, un compte LOCAL du realm (mot de passe) n'a plus de formulaire, sauf par un
  `kc_idp_hint` vide. Un compte local qui porte déjà l'adresse d'un utilisateur du SSO voit, à sa première
  connexion par le SSO, l'étape « lier le compte » de Keycloak (adresse non tenue pour vérifiée : `trustEmail`
  faux). Pour un fournisseur DÉCLARÉ par l'exploitant et marqué de confiance, l'ADR 0129 relie ce compte d'office.
- Ce qui n'est pas fait : un interrupteur dans la console (écran des fournisseurs d'identité) ; le profil Ingress
  standard n'a pas d'alias.
