---
title: Sécuriser un projet, de l'équipe au secret
description: "Guide pas à pas : des droits par groupe, une identité d'exécution qui n'a que ce qu'il lui faut, un mot de passe de base livré à un job sans apparaître nulle part, un accès retiré, et l'audit qui le prouve."
---

**Objectif** : mettre en place un projet que vous pourrez montrer à votre RSSI. Les personnes
reçoivent leurs droits par leur groupe ; les jobs tournent sous une identité aux droits minimaux ;
un mot de passe de base n'apparaît ni dans le code, ni dans la définition du job ; un départ se
règle par une révocation ; le journal d'audit dit qui a fait quoi.

## Prérequis

- le rôle `Tenant Administrator` ;
- `graalctl` connecté **avec votre compte** (une application ne peut pas poser d'affectation) ;
- un projet (`PROJECT_ID`).

Une affectation lie un **rôle** à un **porteur** sur une **ressource**. Une petite fonction évite de
répéter le corps de la requête :

```bash
role_id() {
  graalctl api /roles -q size=200 -o json | jq -r --arg n "$1" '(.content? // .)[] | select(.name == $n) | .id'
}
grant() {   # grant "<rôle>" <user|group|client> <porteur> <type de ressource> <ressource>
  jq -n --arg r "$(role_id "$1")" --arg pt "$2" --arg p "$3" --arg t "$4" --arg i "$5" \
    '{role_id: $r, principal_type: $pt, principal_id: $p, resource_type: $t, resource_id: $i}' \
    | graalctl api /assignments -k assignment -d @- -o json | jq -r .id
}
```

`graalctl api /roles` donne le catalogue des rôles de votre installation ; `GET /roles/{id}/permissions`,
les permissions de chacun.

## 1. Les personnes : par groupe, sur le projet

```bash
DS=$(graalctl api /groups -k group -d '{"name":"data-science"}' -o json | jq -r .id)
LECT=$(graalctl api /groups -k group -d '{"name":"metier-lecture"}' -o json | jq -r .id)

grant "Project Contributor" group "$DS"   project "$PROJECT_ID"
grant "Project Reader"      group "$LECT" project "$PROJECT_ID"
```

Ajoutez les personnes aux groupes (`PUT /groups/{groupId}/users/{userId}`), ou laissez-les venir de
votre annuaire fédéré (SAML, LDAP, Active Directory, OIDC : écran **Paramètres** de la console, côté
administrateur ; un provisionnement SCIM est aussi disponible).

## 2. L'identité d'exécution : le strict nécessaire

Les jobs ne tournent pas sous le compte de celui qui les a créés, mais sous une **identité**. Donnez-lui
ce dont les runs ont besoin, rien de plus :

```bash
RUNNER=$(graalctl api /identities -k identity -d '{"name":"ventes-runner"}' -o json | jq -r .id)
TENANT=$(graalctl whoami -o json | jq -r .tenant)

grant "Catalog Reader"        client "$RUNNER" tenant         "$TENANT"     # lire les tables par leur nom
grant "Infrastructure Reader" client "$RUNNER" infrastructure "$INFRA_ID"   # être placé sur l'infrastructure
```

- `Catalog Contributor` à la place de `Catalog Reader` si les jobs **écrivent** des tables ;
- `Project Contributor` sur le projet si l'identité exécute un workflow qui lance les jobs du projet ;
- le rôle `Job Reader` sur chaque job est posé **automatiquement** à l'identité quand le job est créé :
  c'est lui qui permet au run d'aller chercher son code et ses secrets.

## 3. Un mot de passe de base, livré au job sans traîner nulle part

```bash
# 1. le secret ; son nom deviendra le nom de la variable dans le run
SECRET=$(graalctl api /secrets -k secret \
  -d '{"name":"PG_PASSWORD","data":"<mot de passe>","description":"Base analytique, compte lecture"}' \
  -o json | jq -r .id)

# 2. le droit de l'identité de le lire
grant "Secret Reader" client "$RUNNER" secret "$SECRET"

# 3. le job le cite par son identifiant
graalctl jobs patch "$JOB_ID" -f - <<JSON
[{ "op": "add", "path": "/secrets", "value": ["$SECRET"] },
 { "op": "add", "path": "/options/env", "value": { "PG_HOST": "pg.example.internal", "PG_USER": "lecture" } }]
JSON
```

Dans le run, le code lit une variable d'environnement (ici avec `psycopg`, à mettre dans le `requirements.txt` du job) :

```python
import os
import psycopg

with psycopg.connect(host=os.environ["PG_HOST"], user=os.environ["PG_USER"],
                     password=os.environ["PG_PASSWORD"], dbname="analytique") as conn:
    ...
```

Ce qui s'est passé : au démarrage, un conteneur d'initialisation rappelle l'API **sous l'identité du
job**, récupère les secrets cités **auxquels cette identité a droit**, et les dépose dans
`/workspace/secrets/unseal.properties` ; le script de lancement les exporte en variables
d'environnement du programme. Le secret n'est ni dans la définition du job, ni dans la spécification
du pod, ni dans une ConfigMap, et la console ne le relit jamais.

**Changer le mot de passe** sans toucher au job :

```bash
graalctl api -X PATCH /secrets/$SECRET -d '[{"op":"replace","path":"/data","value":"<nouveau>"}]'
```

Le run suivant reçoit la nouvelle valeur.

## 4. Un accès pour un script ou un agent

Un script qui tourne avec le jeton d'une personne cesse de marcher le jour de son départ, et porte
tous ses droits. Créez une **application** :

```bash
APP=$(graalctl api /applications -k application -d '{"name":"export-bi"}' -o json)
APP_ID=$(echo "$APP" | jq -r .id)
echo "$APP" | jq -r .remote_application_secret     # rendu une seule fois : au coffre
grant "Project Reader" client "$APP_ID" project "$PROJECT_ID"
```

Ses identifiants (`client_id` = l'`id` de l'application) servent au flux `client_credentials`, à
`graalctl login --client-id`, à Terraform et au [serveur MCP](/docs/data-platform/guides/ai-agent-mcp).

## 5. Retirer un accès

**On révoque une affectation, jamais un rôle** : supprimer le rôle le retirerait à tout le monde.

```bash
graalctl api "/assignments" -q resource_type=project -q resource_id=$PROJECT_ID   # les affectations du projet
graalctl api -X DELETE /assignments/<ASSIGNMENT_ID>
```

Pour une personne qui part, retirez-la du groupe (ou de l'annuaire) : ses droits partent avec. Pour
une application, supprimez-la (`DELETE /applications/{applicationId}`).

## 6. L'audit : qui a fait quoi

```bash
graalctl api /audit/actions -q project_id=$PROJECT_ID -q kind=WRITE -q limit=50
graalctl api /audit/actions -q actor=AGENT                    # seulement les agents IA
graalctl api /audit/actions -q result=DENIED                 # seulement les refus
```

Chaque ligne relie une action à son acteur (personne, agent ou appareil) et à sa ressource. Les pages
suivantes se lisent par le curseur de l'en-tête `X-Cursor` ; `GET /audit/actions/export` exporte toute
une période. Dans la console : écran **Journal d'audit**.

## 7. Pour les outils Kerberos

Si vos équipes utilisent des outils qui parlent Kerberos (Spark, Hive, HDFS, un client JDBC), votre
locataire peut avoir un KDC géré par la plateforme. La CLI `graal` du poste donne un ticket par le
SSO, sans mot de passe Kerberos :

```bash
graal login            # SSO du locataire : un code à saisir dans le navigateur
eval "$(graal kinit)"  # ticket du KDC géré, exporté dans le shell
graal whoami           # locataire, realm, utilisateur, fin de session
```

Voir [Ligne de commande et Terraform](/docs/data-platform/cli-and-terraform).

## Pièges

| Symptôme                                                   | Cause                                                                                               |
| ---------------------------------------------------------- | --------------------------------------------------------------------------------------------------- |
| `KeyError: 'PG_PASSWORD'` dans le run, aucune erreur ailleurs | L'identité n'a pas `Secret Reader` sur le secret : un secret sans droit est **omis**, sans erreur |
| La variable du secret n'existe pas                         | Le nom du secret n'est pas un identifiant de shell (`PG-PASSWORD`) : il est ignoré                 |
| `400 MISSING_PARAMETER` sur `POST /assignments`            | Il manque un des cinq champs (`role_id`, `principal_type`, `principal_id`, `resource_type`, `resource_id`) |
| `UNAUTHORIZED` en posant une affectation                   | Vous êtes connecté avec une application, ou sans droit d'octroi sur la ressource                    |
| Une personne garde l'accès après son départ                | Elle avait une affectation **personnelle** en plus de celle de son groupe                          |

## Aller plus loin

- [Rôles et permissions](/docs/data-platform/roles-and-permissions)
- [Secrets et bibliothèques](/docs/data-platform/secrets-and-libraries)
- [Sécurité et gouvernance](/docs/data-platform/security)
