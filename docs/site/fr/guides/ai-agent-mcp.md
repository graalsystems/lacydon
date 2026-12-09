---
title: Brancher un agent IA par le serveur MCP
description: "Guide pas à pas : un compte de service limité à un projet, Claude Code ou claude.ai branché sur le serveur MCP, trois demandes réelles et la trace qu'elles laissent."
---

**Objectif** : confier à un agent IA (Claude Code, Claude Desktop, claude.ai ou tout client MCP) des
tâches sur la Data Platform — diagnostiquer un run, créer et planifier un job, documenter une table —
avec des droits bornés à un projet, et retrouver ensuite tout ce qu'il a fait.

## Prérequis

- le serveur MCP de votre installation : son adresse (ici `https://mcp.example.com`) ;
- le rôle `Tenant Administrator` pour créer le compte de l'agent et lui donner ses droits ;
- un client MCP : ce guide prend Claude Code.

## 1. Choisir sous quel compte l'agent agit

| L'agent travaille…                         | Son compte                                       | Connexion                                    |
| ------------------------------------------ | ------------------------------------------------ | -------------------------------------------- |
| pour vous, à votre poste                   | **le vôtre** : exactement vos droits             | OAuth par le SSO de votre locataire (étape 3) |
| pour une équipe, ou sans personne derrière | **une application** : un compte de service       | jeton de l'application (étape 4)             |

Dans les deux cas, les droits réels sont ceux du compte, vérifiés par l'API à chaque appel. Le serveur
MCP n'a pas de droits à lui ; le locataire vient du jeton, jamais d'un argument d'outil.

## 2. Créer le compte de service de l'agent

Dans la console, **Paramètres › Jetons et agents**, sorte « agent », borné à un
projet. Par l'API :

```bash
APP=$(graalctl api /applications -k application \
  -d '{"name":"agent-ventes","description":"Agent IA du projet ventes"}' -o json)
APP_ID=$(echo "$APP" | jq -r .id)
APP_SECRET=$(echo "$APP" | jq -r .remote_application_secret)   # rendu une seule fois
```

Puis donnez-lui un rôle **sur ce projet seulement**. Commencez par la lecture :

```bash
ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Project Reader") | .id')
cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "client", "principal_id": "$APP_ID",
  "resource_type": "project", "resource_id": "$PROJECT_ID" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

Quand l'agent doit créer et lancer des jobs, passez à `Project Contributor`. Un agent ne peut ni
créer d'application, ni poser d'affectation, ni décider une validation humaine.

## 3. Claude Code ou claude.ai, avec votre propre compte (OAuth)

Si l'exploitant a ouvert la connexion OAuth du serveur (`GRAAL_MCP_PUBLIC_URL`), l'adresse
`/t/<locataire>/mcp` vous fait passer par le SSO de votre locataire :

```bash
claude mcp add --transport http graal https://mcp.example.com/t/<locataire>/mcp
```

Au premier usage, Claude Code ouvre le navigateur sur la page de connexion de votre locataire. Dans
claude.ai, ajoutez un connecteur personnalisé avec la même adresse.

## 4. Un agent sous compte de service (jeton de l'application)

```bash
TOKEN=$(curl -s -X POST "https://sso.example.com/realms/<locataire>/protocol/openid-connect/token" \
  -d grant_type=client_credentials -d "client_id=$APP_ID" -d "client_secret=$APP_SECRET" \
  | jq -r .access_token)

claude mcp add --transport http graal https://mcp.example.com/mcp \
  --header "Authorization: Bearer $TOKEN"
```

Ou, dans la configuration d'un client MCP :

```json
{
  "mcpServers": {
    "graal": {
      "type": "http",
      "url": "https://mcp.example.com/mcp",
      "headers": { "Authorization": "Bearer <jeton>" }
    }
  }
}
```

Un jeton d'accès expire (quelques minutes, selon le réglage de votre fournisseur d'identité) : un
agent automatique en redemande un avant chaque session. Pour un essai en lecture seule, ajoutez
`?profile=read` à l'adresse : la session n'expose alors que les outils de lecture.

## 5. Trois demandes, et les outils qu'elles mobilisent

**« Pourquoi le run de cette nuit de `energy-quality` a-t-il échoué ? »**

```text
list_jobs            → retrouver le job par son nom
list_runs            → le dernier run, son statut
get_run_logs         → le journal, par curseur
get_run_quality      → le rapport des contrôles qualité
```

L'agent répond avec la ligne du journal et le contrôle en cause. Il n'a rien écrit.

**« Crée un job qui agrège les ventes par région, et planifie-le tous les jours à 6 h. »**

```text
list_projects · list_instance_types · list_infrastructures
upload_code          → le script, envoyé comme bibliothèque
create_job           → un type connu du contrat (python)
run_job · get_run · get_run_logs → un premier run, suivi
schedule_job         → le cron 0 6 * * *
```

Il faut ici `Project Contributor`. Si l'agent ne peut pas déduire le type d'instance ou l'identité de
ce que la plateforme connaît, l'outil s'arrête et nomme le geste humain attendu au lieu d'inventer.

**« Documente la table `ventes` et classe ses colonnes. »**

```text
search_catalog · get_table · preview_table
set_table_description
set_column_classification
```

Ces écritures exigent le droit de modification sur le catalogue ; le propriétaire de la table est
notifié.

## 6. Retrouver ce que l'agent a fait

- chaque job créé porte les étiquettes `graal.systems/created-by: agent` et
  `graal.systems/agent: agent-mcp` ; chaque run lancé porte l'initiateur `agent-mcp` ;
- chaque écriture pousse une notification au propriétaire du projet et allume le badge « Agent » de
  la console ;
- le journal d'audit relie chaque action à son acteur :

```bash
graalctl api /audit/actions -q actor=AGENT -q limit=20
```

Pour retirer la main à l'agent : révoquez son affectation (ou supprimez l'application). Ses jetons
cessent de valoir à leur expiration.

## Ce que l'agent ne peut pas faire, par construction

- **rien de destructif par défaut** : les sept outils qui annulent ou suppriment ne sont enregistrés
  que sur un serveur local où l'exploitant pose `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` ;
- supprimer un projet, un job, un workflow, un secret ou une table reste un geste humain ;
- aucune valeur de secret ne sort d'un outil, et aucun outil n'en accepte en argument.

Et une précision qui compte : **ce que les outils rendent passe par le modèle de langage de votre
client**. Si ce modèle est hébergé par un tiers, choisissez les projets ouverts à l'agent en
conséquence (voir [Souveraineté et architecture](/docs/data-platform/sovereignty)).

## Pièges

| Symptôme                                     | Cause                                                                                         |
| -------------------------------------------- | --------------------------------------------------------------------------------------------- |
| `401` après quelques minutes                 | Le jeton d'accès a expiré : redemandez-en un, ou passez par OAuth (étape 3)                  |
| `404` sur `/t/<locataire>/mcp`               | La connexion OAuth n'est pas ouverte sur ce serveur                                           |
| L'agent voit les projets mais n'écrit rien   | Rôle de lecture seulement, ou session ouverte avec `?profile=read`                            |
| `cancel_run` n'existe pas pour l'agent       | Voulu : les outils destructifs sont fermés par défaut                                         |
| Erreur `feature_disabled`                    | La fonction est coupée sur l'installation : l'agent ne doit pas réessayer                     |

## Aller plus loin

- [Agents IA (MCP)](/docs/data-platform/mcp) : les 144 outils, les modes d'authentification, la
  configuration
- [Rôles et permissions](/docs/data-platform/roles-and-permissions)
- [Les deux produits](/docs/products) : les agents de graal Agentic Platform opèrent la Data Platform
  par ce serveur, sous validation humaine
