---
title: Maintenance des tables
description: Fusionner les petits fichiers, expirer les anciens instantanés et supprimer les fichiers orphelins d’une table Iceberg, à la demande, sur le Trino de votre organisation.
---

Une table écrite par petits lots accumule de petits fichiers et des versions, et les lectures ralentissent. Depuis
la fiche d’une table du [catalogue de données](/docs/data-platform/catalog), dans l’onglet **Statistiques**, ou par
l’API, vous pouvez demander trois opérations :

| Opération                       | Ce qu’elle fait                                                               | Permission        |
| ------------------------------- | ----------------------------------------------------------------------------- | ----------------- |
| Fusionner les petits fichiers   | réécrit les petits fichiers de données en fichiers plus gros                  | `/catalog/edit`   |
| Expirer les anciens instantanés | retire les versions de la table plus anciennes que la durée de conservation   | `/catalog/delete` |
| Supprimer les fichiers orphelins | efface les fichiers plus anciens que cette durée qu’aucune version ne désigne | `/catalog/delete` |

Les deux dernières suppriment pour de bon : on ne revient pas à une version expirée. La conservation est de
**7 jours au moins**.

La fusion n’efface pas les fichiers qu’elle remplace : ils restent tant qu’une version de la table les utilise. Pour
libérer du stockage, demandez plus tard **à la fois** l’expiration des anciens instantanés et la suppression des
fichiers orphelins, une fois ces versions plus anciennes que la durée de conservation.

## Ce qu’il faut

Le travail est fait par le **Trino dédié** de votre organisation, avec le catalogue du lac. Il n’est pas démarré
pour vous : une demande faite pendant qu’il est arrêté attend, et échoue au bout de 24 heures. La maintenance
consomme les ressources de ce moteur pendant qu’elle s’exécute.

## Suivre une demande

Une demande est mise en file, puis s’exécute en arrière-plan. La fiche montre son état (en file, en cours,
réussie, en échec, annulée), qui l’a faite, combien de temps elle a pris et, avant et après, le nombre de fichiers
de données, leur taille moyenne, la taille de la version courante et le nombre d’instantanés. Une seule demande à
la fois par table ; celle qui n’a pas commencé peut être annulée. Les demandes terminées sont gardées 180 jours.

Les écritures peuvent continuer pendant la fusion.

## Par l’API

```bash
TABLE="$GRAAL_API/layers/$LAYER/databases/$DATABASE/tables/$TABLE_ID"

# fusionner les fichiers de moins de 128 Mo, puis expirer les instantanés de plus de 14 jours
curl -s -X POST "$TABLE/maintenance" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -H "Content-Type: application/json" \
  -d '{"operations": ["optimize", "expire_snapshots"], "retention_days": 14, "merge_below_mb": 128}'

# les dernières demandes
curl -s "$TABLE/maintenance" -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

La plateforme ne planifie pas la maintenance elle-même : appelez l’API depuis votre planificateur pour l’exécuter
régulièrement.

## Pour l’exploitant

| Réglage                                            | Défaut  | Effet                                                       |
| -------------------------------------------------- | ------- | ----------------------------------------------------------- |
| `GRAAL_ICEBERG_MAINTENANCE_ENABLED`                | `true`  | désactivé : l’API répond 501                                |
| `GRAAL_ICEBERG_MAINTENANCE_STATEMENT_TIMEOUT`      | `PT1H`  | durée maximale d’une opération                              |
| `GRAAL_ICEBERG_MAINTENANCE_CONCURRENCY`            | `4`     | demandes traitées en même temps, une par organisation       |
| `GRAAL_ICEBERG_MAINTENANCE_ENGINE_WAIT`            | `PT24H` | attente d’un moteur démarré avant l’échec                   |
| `GRAAL_ICEBERG_MAINTENANCE_HISTORY_RETENTION_DAYS` | `180`   | âge des demandes terminées qui sont effacées ; `0` les garde |

Les moteurs déployés avant l’ajout de cette fonction doivent être redéployés pour refuser une conservation plus
courte fixée par une session.
