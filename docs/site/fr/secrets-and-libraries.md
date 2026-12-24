---
title: Secrets et bibliothèques
description: Comment le code, les dépendances et les mots de passe entrent dans un run — et pourquoi un secret ne passe pas par l'environnement du job.
---

Un job qui ne lit que des fichiers publics est un job de démonstration. Un job réel a besoin de
**son code**, de **ses dépendances** et d'**un identifiant** pour joindre une base ou un stockage.
Ces trois choses arrivent par trois chemins différents, et les confondre est la cause la plus
fréquente d'un run qui échoue sur un accès refusé.

## Les bibliothèques : ce qui arrive dans `/workspace`

Une **bibliothèque** est un fichier que le planificateur dépose dans le conteneur du run avant de
le démarrer. C'est le mécanisme par lequel arrive **le code lui-même**, pas seulement les
dépendances.

Les bibliothèques forment une étagère commune à toute l'organisation : chaque membre voit et télécharge chacune
d'elles, ne mettez donc jamais de secret dans une bibliothèque.

```bash
# 1. envoyer le fichier — l'API rend une clé
curl -s -X POST "$GRAAL_API/libraries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -F file=@traitement.py
# → [{"key":"…","name":"traitement.py",…}]

# 2. référencer la clé dans le job
#    "libraries": [{"type": "file", "key": "<la clé rendue>"}]
#    "options":   {"type": "python", "file": "traitement.py", …}
```

`options.file` désigne le fichier **tel qu'il apparaîtra dans `/workspace`**, c'est-à-dire son nom
d'origine — pas la clé.

### Les dépendances Python

L'image d'exécution `python` installe au démarrage ce qu'elle trouve dans `/workspace` :
un `requirements.txt`, ou des archives (`.whl`, `.tar.gz`). Envoyez-les comme bibliothèques, au
même titre que le code.

L'installation se fait **sous l'utilisateur non privilégié du conteneur**, pas en root : l'image
est préparée pour ça. Vous n'avez rien à configurer.

:::note[Pourquoi pas une image sur mesure ?]
Vous le pouvez : chaque type de runtime résout son image par une table de configuration, et vous
pouvez y pointer la vôtre (voir [images de runtime](/docs/data-platform/runtime-images)). Construire une image
a du sens quand les dépendances sont lourdes et stables ; une bibliothèque a du sens quand elles
changent avec le code.
:::

## Les secrets : ce qui n'a pas le droit de traîner

Un **secret de projet** est scellé en base : chiffré en AES-256-GCM, avec une clé dérivée par
locataire, et le nom de la clé sert de donnée authentifiée — un secret déplacé d'une entrée à une
autre ne se déchiffre pas. Détail sur la page [sécurité](/docs/data-platform/security).

Au lancement d'un run, un **conteneur d'initialisation** rappelle l'API **avec l'identité du job**,
récupère les secrets que le job cite **et** auxquels cette identité a droit, et les dépose dans un
fichier du conteneur, `/workspace/secrets/unseal.properties`. Le script de lancement les exporte
alors en **variables d'environnement du programme**, une par secret, sous le nom du secret.

Ce détour n'est pas de la cérémonie. Il donne trois choses que des variables posées dans la
définition du job ne donnent pas :

1. **Le secret n'apparaît pas dans la définition du job**, donc pas dans un export, pas dans une
   copie de configuration, pas dans une capture d'écran.
2. **Il n'apparaît ni dans la spécification du pod, ni dans une ConfigMap** : il n'existe que dans le
   conteneur du run, le temps du run.
3. **Les droits s'appliquent** : c'est l'identité du job qui demande, pas celle de la personne qui
   a créé le job. Un secret cité auquel l'identité n'a pas droit est **omis**, sans erreur.

### Un secret, de bout en bout

```bash
# 1. créer le secret : son nom deviendra le nom de la variable
curl -s -X POST "$GRAAL_API/secrets" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.secret+json' \
  -d '{"name":"PG_PASSWORD","data":"<mot de passe>"}'
# → {"id":"…","name":"PG_PASSWORD",…}

# 2. donner à l'identité du job le rôle « Secret Reader » sur ce secret (POST /assignments)
# 3. citer le secret dans le job : "secrets": ["<id du secret>"]
```

```python
# 4. dans le run
import os
password = os.environ["PG_PASSWORD"]
```

Un nom de secret qui n'est pas un identifiant de shell (`PG-PASSWORD`) n'est pas exporté. Le guide
[Sécuriser un projet](/docs/data-platform/guides/secure-project) déroule ces étapes avec `graalctl`,
rotation comprise.

### Tel quel, ou en base64

Le champ `data` d'un secret est rangé tel que vous l'écrivez. C'est celui qui ouvre le secret qui
décide de ce qu'il faut écrire :

| Le secret est ouvert par | Reconnu à | Écrire dans `data` |
| --- | --- | --- |
| votre programme : un job le cite dans ses `secrets` | | la valeur telle quelle |
| la plateforme : le secret d'une connexion de données | étiquette `lowcode-host` (et `lowcode-api-host` pour OAuth) | la valeur en **base64** |
| la plateforme : identifiant de registre, clé d'un bucket, mot de passe d'un entrepôt ou d'un flux externe, mot de passe ou keytab d'une identité Kerberos | ce qui le désigne | la valeur en **base64** |

La plateforme ne devine jamais : une valeur qui n'est pas en base64 là où le base64 est attendu est
refusée (400), et un mot de passe qui se trouve être du base64 valide serait lu comme un autre mot de
passe.

```bash
# le mot de passe d'une connexion vers db.example.internal:5432
curl -s -X POST "$GRAAL_API/secrets" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.secret+json' \
  -d '{"name":"PG_CONNECTION","data":"'"$(printf %s "$PASSWORD" | base64 | tr -d '\n')"'",
       "labels":{"graal.systems/project":"<id du projet>","lowcode-host":"db.example.internal:5432"}}'
# → {"id":"…"} : le secret_id de la connexion
```

Dans la console, vous saisissez la valeur telle quelle, dans le formulaire **Nouvelle connexion** et
quand vous remplacez la valeur d'un secret que la plateforme ouvre : la console l'encode. Le keytab
fait exception, on le colle déjà en base64.

Une clé privée garde ses lignes : collez-la, ou importez son fichier, là où la console demande le secret
d'une connexion SFTP, la clé d'un compte de service, la clé d'un entrepôt Snowflake ou la nouvelle valeur
d'un secret. Elle reste masquée. Une valeur que lit un job tient sur une seule ligne (elle devient une
variable d'environnement) : encodez un texte plus long en base64 et décodez-le dans le programme.

**Après une mise à jour** : une connexion dont le mot de passe, le jeton, le secret client ou la clé a été
saisi dans le formulaire **Nouvelle connexion** d'une version antérieure le conserve non encodé ; il est
donc refusé, ou lu comme une autre valeur quand il se trouve être du base64 valide (8 lettres et chiffres
le sont) : remplacez une fois la valeur de son secret, dans la console. Si vous saisissiez vous-même le
base64 dans ce formulaire, saisissez désormais la valeur telle quelle.

## `options.env` : ce qu'il faut y mettre, et ce qu'il ne faut pas

| À mettre                                                  | À ne pas y mettre                                    |
| --------------------------------------------------------- | ---------------------------------------------------- |
| Le nom d'un bucket, un chemin, une date de traitement     | Un mot de passe, une clé d'API, un jeton             |
| Un niveau de journalisation, un drapeau de fonctionnalité | Une chaîne de connexion complète                     |
| L'adresse d'un service interne                            | Tout ce dont la fuite vous obligerait à une rotation |

La règle courte : **l'environnement décrit, il n'authentifie pas.**

## La clé racine et les coffres existants

- **La clé racine des secrets se génère à l'installation**, se sauvegarde et se change sans perdre
  les secrets, par une rotation (voir [installation](/docs/data-platform/installation)).
- **Aucun coffre tiers n'est requis.** Un locataire qui en possède déjà un peut le désigner pour
  ses secrets.

## Pour aller plus loin

- [Sécuriser un projet](/docs/data-platform/guides/secure-project) — groupes, identité minimale, secrets, audit, pas à pas
- [Un projet dbt](/docs/data-platform/guides/dbt-project) — un profil dbt qui lit ses identifiants par `env_var()`
- [Sécurité et gouvernance](/docs/data-platform/security) — le chiffrement, en détail
- [Rôles et permissions](/docs/data-platform/roles-and-permissions) — donner à une identité le droit de lire un secret
- [Images de runtime](/docs/data-platform/runtime-images) — quand construire une image plutôt qu'envoyer une bibliothèque
