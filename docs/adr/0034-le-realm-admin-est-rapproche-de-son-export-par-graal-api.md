# ADR 0034 — Le realm `admin` est rapproché de son export versionné par graal-api, sur la réplique leader

**Date** : 2026-10-06 · **Statut** : proposée · **Portée** : `backend/app` (`iam/keycloak/realmsync`),
`deploy/graal` (montage du ConfigMap du realm), `deploy/keycloak` (export du realm) · **Ferme** : la dette 1 de
`deploy/CLAUDE.md`

## Contexte

`kc.sh start --import-realm` n'importe que les realms **absents**. Passé le premier démarrage, toute
modification de `deploy/keycloak/realm-export.admin.json` — une URI de redirection, un thème, un rôle — était
ignorée **en silence** : le ConfigMap changeait, le realm vivant non. La seule voie était la console
d'administration, qui devenait la source de vérité à la place de git.

Ophélie a réglé le même problème par un Job PostSync, dans le chart de l'application, qui rejoue l'export par
l'API d'administration avec l'image du backend.

## Options

| | Option | Quand ça s'applique | Ce qu'il faut ajouter | Verdict |
|---|---|---|---|---|
| A | Job PostSync dans `deploy/keycloak` avec `keycloak-config-cli` | à chaque sync de `graal-keycloak` | une image tierce à recopier dans Harbor (pipeline de miroir, scan, signature), et son mode « managed » à dompter pour ne JAMAIS toucher aux utilisateurs ni aux secrets | Écartée : une image de plus dans la chaîne d'approvisionnement, pour un rapprochement que graal-api sait déjà faire |
| B | Job PostSync dans `deploy/graal`, image graal-api (le modèle d'Ophélie) | à chaque sync de `graal`… **pas** à celle de `graal-keycloak` | un Job | Écartée : l'export vit dans `deploy/keycloak`. Une modification du realm synchronise `graal-keycloak`, pas `graal` : le Job ne tournerait pas au moment où il le faut. Le placer dans `deploy/keycloak` lierait ce chart au tag de l'image graal-api |
| C | **graal-api, en boucle, sur la réplique leader**, qui lit l'export monté depuis le ConfigMap de `deploy/keycloak` | ≈ 1 min (mise à jour du volume par le kubelet) + au plus `interval` (2 min) après TOUTE sync qui change l'export, quel que soit le chart synchronisé | un montage `configMap` `optional` dans `deploy/graal`, une boucle dans graal-api | **Retenue** |

## Décision

**Option C.**

1. **Source** : le ConfigMap `graal-keycloak-realm-import` (rendu par `deploy/keycloak`, URLs déjà substituées
   par le chart), monté dans graal-api sur `/etc/graal/keycloak-realm`, **sans `subPath`** — le kubelet met le
   fichier à jour sur place, aucun pod ne redémarre — et `optional` : sans le chart Keycloak, graal-api démarre
   et le dit en WARN. Propriétés : `keycloak.realm-sync.file` (`GRAAL_KEYCLOAK_REALM_SYNC_FILE`, vide = coupé),
   `keycloak.realm-sync.interval` (`GRAAL_KEYCLOAK_REALM_SYNC_INTERVAL`, défaut `PT2M`). Chart :
   `api.keycloak.realmSync`.
2. **Qui** : la réplique **leader**, avec la MÊME élection que le suivi des runs (`LeaderElection`, verrou
   consultatif PostgreSQL). Le client d'administration existant de graal-api (compte de provisionnement du realm
   `master`) fournit le jeton ; les appels passent par l'API REST d'administration en JSON brut (le document relu
   est renvoyé entier : aucune perte par une représentation Java plus ancienne que le serveur).
3. **Quoi** (`RealmReconciler`), configuration seulement :
   - réglages du realm (nom affiché, thèmes, langues, politique de connexion, événements, `sslRequired`) ;
   - rôles du realm : créés s'ils manquent, description alignée ;
   - clients existants : nom, description, activation, URLs (`rootUrl`, `baseUrl`, `adminUrl`),
     **`redirectUris`, `webOrigins`**, flux (`standardFlow`, `implicitFlow`, `directAccessGrants`,
     `serviceAccounts`), `frontchannelLogout`, et les **attributs nommés par l'export** (ajoutés ou alignés) ;
   - un client **public** absent est créé ; un client **confidentiel** absent ne l'est pas (son secret et son
     compte de service viennent de l'import initial) : WARN.
4. **Jamais** : un utilisateur, un mot de passe, un secret de client, le type public/confidentiel, le SMTP, un
   fournisseur d'identité, une **suppression** (rôle, client, attribut ou URI absents de l'export restent). Une
   valeur qui porte encore un `${…}` (substitué par Keycloak à l'import, pas par le chart) n'est jamais poussée.
5. **Idempotent** : rien n'est écrit quand le vivant est conforme ; chaque écart corrigé est journalisé en INFO
   (`realm rapproché de l'export : client graal-ui : redirectUris`). Keycloak absent ou en démarrage : WARN, le
   tour suivant réessaie.

## Conséquences

- **git redevient la source de vérité du realm `admin`** pour ce qui précède. Un réglage changé à la main dans
  la console sur l'un de ces champs est **refermé** au tour suivant — c'est voulu. Le grant `password` du client
  `graal-ui` (ouvert à la main par le seed de la pile A) devient une valeur du chart, `realm.uiDirectAccessGrants`
  (`false` par défaut, `true` dans `dev/k3d/platform/values/keycloak-local.yaml`).
- Les realms **tenants** ne sont pas concernés : graal-api les crée lui-même (`GRAAL_KEYCLOAK_*`).
- Un client confidentiel AJOUTÉ à l'export après le premier import n'apparaît pas tout seul : le créer (avec son
  secret dans le coffre) reste un geste. C'est la limite assumée de « jamais un secret ».
- Aucun objet nouveau dans `deploy/` hors un volume `configMap` ; aucune image nouvelle ; ni Secret, ni Role.

## Ce qui ferait changer d'avis

- Un besoin de rapprocher AUSSI les utilisateurs, les secrets ou les fournisseurs d'identité du realm : ce
  n'est plus une réconciliation de configuration, et un outil dédié (`keycloak-config-cli`, recopié dans
  Harbor par la chaîne d'approvisionnement) deviendrait le bon choix.
- graal-api sorti du namespace de Keycloak (le montage du ConfigMap ne traverse pas les namespaces).
- Un export qui grossit au point qu'un tour toutes les deux minutes coûte : passer à une empreinte du fichier
  et ne rapprocher qu'au changement.

## Preuves

`RealmReconcilerTest` (6 : listes de chaînes comparées comme des ensembles — Keycloak rend ses langues et URIs dans son ordre, URI changée qui atteint le realm, secrets/SMTP/attributs posés à la main intacts,
idempotence, rôles jamais supprimés, client public créé sans `id` ni `secret`, confidentiel jamais créé, `${…}`
jamais poussé), `KeycloakRealmSyncTest` (Keycloak simulé : vrais chemins de l'API d'administration, jeton porté,
document renvoyé entier ; rien hors du leader), et la preuve k3d décrite dans `deploy/CLAUDE.md` (dette 1).
