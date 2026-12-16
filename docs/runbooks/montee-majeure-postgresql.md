# Runbook — monter la majeure PostgreSQL d'un entrepôt géré

**Portée** : les entrepôts PostgreSQL GÉRÉS par graal (ADR 0100 : StatefulSet sur l'image officielle ; ADR 0119 : cluster
Zalando adopté). Décision et conception : addendum du 2026-12-16 de l'[ADR 0100](../adr/0100-entrepots-geres-dans-le-namespace-du-client.md).
La cible est la configuration de la plateforme (`managed.images.postgresql` ; `zalando.default-version`), jamais un paramètre
de l'appel. Un changement de configuration ne touche aucune base existante.

**Preuve locale (Docker seul)** : `dev/postgres/preuve-montee-majeure.sh [17 [18]]` rejoue les trois scripts du Job, extraits du
code, dans ses conditions (uid 999, racine en lecture seule, aucune capacité), puis démarre la nouvelle majeure sur `pgdata<N>`
et l'ancienne sur `pgdata`. À jouer avant d'accepter une nouvelle majeure cible (image `postgres:<N>`).

## Avant

1. **Déployer graal-api** avec la cible voulue (image `postgres:<N>`, `defaultVersion`, image Spilo de la cible) : les bases
   existantes ne bougent pas, les nouvelles naissent en N.
2. **Une sauvegarde qu'on sait restaurer.** Base gérée : le volume est gardé tel quel (la copie ne le modifie pas), mais prenez
   un `pg_dumpall` hors cluster si la base est précieuse. Cluster adopté : `adopt.backup_secret` posé ET un base backup visible
   (l'opération refuse sinon).
3. **Place** : la base gérée exige de la place pour une seconde copie sur son volume (le `precheck` refuse avant toute écriture).
4. **Prévenir** : une base gérée est ARRÊTÉE pendant la copie (de l'ordre du temps d'un `pg_dumpall` + restauration + comptage).
5. Cluster adopté : le mode de montée de majeure de l'opérateur doit être `manual` ou `full`, et l'image Spilo configurée
   embarquer les binaires de la cible (Spilo N : N-3 à N).

## Lancer (une base à la fois)

```sh
curl -X POST -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" "$API/datawarehouses/$ID/upgrade"   # 202
curl -s ... "$API/datawarehouses/$ID" | jq '.status,.version'     # starting → running ; version = la cible
```

Base gérée, côté cluster (lecture) :

```sh
kubectl -n $NS get sts dw-<sig> -o jsonpath='{.metadata.annotations}'        # graal.systems/upgrade-phase
kubectl -n $NS logs job/dw-<sig>-upgrade-<N> -c copy                          # précontrôle, comparaison, « copy: done »
```

La copie affiche la comparaison (`diff -u`) en cas d'écart : rien n'est basculé tant que le Job n'a pas réussi.

## Si la copie échoue (`status: failed`)

La base est ARRÊTÉE sur son ancienne majeure, intacte. Lire le journal du Job, corriger (place, extension manquante…) puis :
- **relancer** : `POST …/upgrade` (retire le Job et la copie partielle, repart) ;
- **abandonner** : `POST …/start` (retire la montée, l'ancienne base repart).

## Après la bascule : valider, puis nettoyer

Le répertoire d'avant (`pgdata`) reste sur le volume ; `graal.systems/previous-image` et `previous-pgdata` en gardent la trace.
Valider d'abord : connexion des clients, un run de migration, les comptages métier, une semaine de charge réelle.

**Retour arrière** (seulement avant que des écritures aient été prises en N, sinon elles sont perdues) : arrêter la base, remettre
l'image `previous-image` sur les conteneurs `database` et `accounts` et `PGDATA` sur `previous-pgdata`, redémarrer.
**Nettoyage** (après validation) : supprimer `pgdata` et les marqueurs `.graal-upgrade-<N>.ok` du volume par un pod éphémère du
namespace. Rien ne le fait automatiquement : l'espace est le prix du retour arrière.

## Cluster adopté (opérateur)

`POST …/upgrade` patche `spec.postgresql.version` et `spec.dockerImage` ; l'opérateur fait le `pg_upgrade` en place (le cluster
doit tourner). Suivre l'état du CR (`Updating` → `Running`) et `SELECT version()`. Refus 409 nommé : standby, sans
archive, arrêté, déjà à la cible. Le retour arrière d'un `pg_upgrade` de l'opérateur est une restauration depuis l'archive.
