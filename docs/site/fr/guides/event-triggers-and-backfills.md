---
title: Déclencher sur un événement, rejouer le passé
description: "Guide pas à pas : lancer un job à l'arrivée d'un fichier, à la fin d'un autre run ou par un webhook signé, puis rejouer une planification sur des dates passées (backfill)."
---

**Objectif** : sortir de la seule planification horaire. Un job part quand un fichier arrive dans un
bucket, quand un autre workflow se termine, ou quand un système tiers appelle un webhook signé ; et
quand une correction l'exige, on rejoue un mois de traitements passés en une requête.

## Prérequis

- un projet (`PROJECT_ID`) et un job ou un workflow à déclencher (par exemple ceux du
  [pipeline planifié](/docs/data-platform/guides/scheduled-pipeline)) ;
- le droit de lancer un run de la cible, et de lire la source ;
- `graalctl` connecté à votre locataire.

Les déclencheurs se créent par l'API (`POST /projects/{projectId}/triggers`), par la console
(menu **Déclencheurs**) ou par un agent (outil MCP `create_trigger`).

## 1. À l'arrivée d'un fichier dans un bucket

```bash
BUCKET_ID=$(graalctl api /buckets -o json | jq -r '(.content? // .)[0].id')

cat > trigger-fichier.json <<JSON
{
  "name": "nouveau-releve",
  "type": "object_created",
  "source_kind": "bucket",
  "source_id": "$BUCKET_ID",
  "prefix": "entrant/releves/",
  "target_kind": "job",
  "target_id": "$JOB_ID",
  "infrastructure_id": "$INFRA_ID"
}
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-fichier.json
```

Chaque objet déposé sous `entrant/releves/` lance un run du job. Le run reçoit l'identifiant du déclencheur dans
`GRAAL_TRIGGER` et la description de l'événement dans `GRAAL_TRIGGER_EVENT`.

`infrastructure_id` dit où part le run ; sans lui, c'est l'infrastructure de la planification cron
de la cible.

Ce qui compte comme un nouveau fichier :

- la plateforme regarde le bucket toutes les 30 secondes ; aucune notification du stockage n'est
  nécessaire ;
- les objets **déjà présents** à la première vérification qui suit la création du déclencheur (ou un
  changement de bucket ou de préfixe) ne lancent rien ;
- ensuite, un nom jamais vu lance un run, de même qu'un fichier réécrit avec un autre contenu (un autre
  ETag) ;
- une vérification lit les objets sous le préfixe dans l'ordre des noms, 100 000 au plus
  (`graal.system.triggers.scan-limit`, réglé par l'exploitant de la plateforme). Les fichiers au-delà ne
  sont pas lus et ne lancent rien tant qu'ils restent au-delà ; celui qui repasse sous la borne, parce que
  des fichiers placés avant lui ont été retirés, compte comme nouveau. Utilisez un préfixe qui ne grossit
  pas indéfiniment, ou déplacez les fichiers traités ;
- une vérification lance 1 000 runs au plus par déclencheur ; les fichiers restants lancent les leurs aux
  vérifications suivantes.

Le stockage a une minute pour répondre à une vérification (`graal.system.triggers.list-timeout`).

Une vérification qui échoue (stockage qui refuse, ne répond pas ou injoignable, bucket supprimé), ou qui s'arrête à la
borne, apparaît dans les [événements du déclencheur](#4-voir-ce-quun-déclencheur-a-lancé) : une ligne par
cause, clé `sensor:…`, avec la raison (en anglais). La ligne disparaît à la première vérification qui
réussit.

**Après une mise à jour** : les versions antérieures ne lisaient que les 1 000 premiers noms sous le préfixe, et
jamais un bucket géré. Les fichiers qu'elles n'ont pas lus sont enregistrés à la première vérification et ne lancent
rien : lancez vous-même le job pour ceux qui comptent encore. Seule exception, parmi les 1 000 premiers noms : un
fichier écrit depuis que le déclencheur surveille lance son run.

## 2. À la fin d'un autre run

```bash
cat > trigger-chaine.json <<JSON
{
  "name": "apres-le-pipeline-energie",
  "type": "run_completed",
  "source_kind": "workflow",
  "source_id": "$WF_ENERGIE",
  "statuses": ["complete"],
  "target_kind": "workflow",
  "target_id": "$WF_RAPPORT"
}
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-chaine.json
```

`statuses` choisit les fins qui déclenchent : `complete` (le défaut), `failed`, `killed`. Un
déclencheur sur `["failed"]` lance par exemple un job de diagnostic ou de remise en état.

C'est la façon de chaîner deux workflows tenus par des équipes différentes, sans les fusionner en
un seul graphe.

## 3. Par un webhook signé

```bash
cat > trigger-webhook.json <<JSON
{ "name": "fin-export-erp", "type": "webhook", "target_kind": "job", "target_id": "$JOB_ID" }
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-webhook.json -o json | jq '{id, hook_url, secret}'
```

La réponse rend `hook_url` (l'adresse publique à appeler) et `secret`, **une seule fois** : rangez-le
dans le coffre du système appelant. Un nouveau secret s'obtient par
`POST /triggers/{triggerId}/secret`.

L'appelant signe chaque requête ; aucun jeton n'est demandé :

```bash
BODY='{"lot":"2026-11-30","lignes":12840}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$TRIGGER_SECRET" -hex | sed 's/^.* //')

curl -s -X POST "$HOOK_URL" \
  -H 'Content-Type: application/json' \
  -H "X-Graal-Timestamp: $TS" \
  -H "X-Graal-Signature: sha256=$SIG" \
  -H "X-Graal-Delivery: export-erp-2026-11-30" \
  -d "$BODY"
```

- réponse `202` : un run est lancé ;
- l'horodatage doit être à moins de cinq minutes de l'horloge du serveur ;
- `X-Graal-Delivery` déduplique : une livraison déjà reçue ne lance rien et répond `200` ;
- un corps JSON de 3 000 caractères au plus est passé au run dans `GRAAL_TRIGGER_EVENT` ;
- tout refus (déclencheur inconnu ou désactivé, mauvaise signature, horodatage hors délai) rend le
  même `401`, sans dire lequel.

## 4. Voir ce qu'un déclencheur a lancé

```bash
graalctl api /projects/$PROJECT_ID/triggers           # les déclencheurs, sans leur secret
graalctl api /triggers/<TRIGGER_ID>/events            # chaque événement et le run qu'il a lancé
```

Pour suspendre un déclencheur sans le perdre :

```bash
graalctl api -X PATCH /triggers/<TRIGGER_ID> -d '[{"op":"replace","path":"/enabled","value":false}]'
```

L'effet est immédiat, même pendant qu'une vérification lance des runs. Un webhook est alors refusé, et un run qui
se termine ne lance rien. Les fichiers qui arrivent entre-temps ne sont pas perdus : ils lancent leur run quand le
déclencheur est réactivé. Pour les laisser de côté, supprimez le déclencheur et créez-le de nouveau.

## 5. Rejouer une planification sur des dates passées (backfill)

Un backfill crée **un run par échéance de la planification cron** de la cible sur l'intervalle
demandé. Chaque run reçoit la date qu'il traite dans `GRAAL_LOGICAL_DATE` : votre code doit lire
cette variable plutôt que la date du jour.

```python
import os, datetime
jour = datetime.date.fromisoformat(os.environ["GRAAL_LOGICAL_DATE"][:10])
```

Pour rejouer novembre, trois runs à la fois au plus :

```bash
cat > backfill.json <<'JSON'
{ "start": "2026-11-01T00:00:00Z", "end": "2026-11-29T23:59:59Z", "max_parallel": 3 }
JSON
BF=$(graalctl api /jobs/$JOB_ID/backfills -d @backfill.json -o json | jq -r .id)
graalctl api /jobs/$JOB_ID/backfills/$BF        # total, pending, launched, succeeded, failed
```

- la cible doit avoir une planification **cron** : c'est elle qui donne les échéances ;
- `end` ne peut pas être dans le futur ;
- `max_parallel` va de 1 à 5 ;
- les runs passent par le même chemin qu'un run manuel, quotas compris ;
- un workflow se rejoue de la même façon : `POST /workflows/{workflowId}/backfills` ;
- un backfill en cours s'annule par `DELETE /jobs/{jobId}/backfills/{backfillId}`.

## Pièges

| Symptôme                                         | Cause                                                                                   |
| ------------------------------------------------ | --------------------------------------------------------------------------------------- |
| Le déclencheur sur bucket ne part pas            | Le fichier était déjà là à la création, ou il n'est pas sous `prefix` ; sinon lisez la ligne `sensor:…` dans les événements du déclencheur |
| `401` sur le webhook                             | Signature calculée sur un autre corps (espaces, retour à la ligne), ou horloge décalée |
| Le backfill est refusé                           | La cible n'a pas de planification cron, ou `end` est dans le futur                      |
| Tous les runs du backfill traitent la même date  | Le code lit la date du jour au lieu de `GRAAL_LOGICAL_DATE`                             |

## Aller plus loin

- [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline)
- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [Agents IA (MCP)](/docs/data-platform/mcp) : `create_trigger`, `list_trigger_events`,
  `create_backfill`, `get_backfill`
