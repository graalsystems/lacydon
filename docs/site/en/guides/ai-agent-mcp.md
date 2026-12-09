---
title: Connect an AI agent through the MCP server
description: "Step-by-step guide: a service account limited to one project, Claude Code or claude.ai connected to the MCP server, three real requests and the trail they leave."
---

**Goal**: hand an AI agent (Claude Code, Claude Desktop, claude.ai or any MCP client) tasks on the
Data Platform — diagnose a run, create and schedule a job, document a table — with rights bounded to
one project, and find everything it did afterwards.

## Prerequisites

- your installation's MCP server: its address (here `https://mcp.example.com`);
- the `Tenant Administrator` role, to create the agent's account and give it its rights;
- an MCP client: this guide uses Claude Code.

## 1. Choose which account the agent acts under

| The agent works…                            | Its account                                      | Connection                                   |
| ------------------------------------------- | ------------------------------------------------ | -------------------------------------------- |
| for you, at your workstation                | **yours**: exactly your rights                   | OAuth through your tenant's SSO (step 3)     |
| for a team, or with nobody behind it        | **an application**: a service account            | the application's token (step 4)             |

In both cases, the actual rights are the account's, checked by the API on every call. The MCP server
has no rights of its own; the tenant comes from the token, never from a tool argument.

## 2. Create the agent's service account

In the console, **Settings › Tokens and agents**, kind "agent", bounded to one project. Through the
API:

```bash
APP=$(graalctl api /applications -k application \
  -d '{"name":"agent-ventes","description":"AI agent for the ventes project"}' -o json)
APP_ID=$(echo "$APP" | jq -r .id)
APP_SECRET=$(echo "$APP" | jq -r .remote_application_secret)   # returned only once
```

Then give it a role **on this project only**. Start with read access:

```bash
ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Project Reader") | .id')
cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "client", "principal_id": "$APP_ID",
  "resource_type": "project", "resource_id": "$PROJECT_ID" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

When the agent needs to create and start jobs, move to `Project Contributor`. An agent can neither
create an application, nor make an assignment, nor decide a human approval.

## 3. Claude Code or claude.ai, with your own account (OAuth)

If the operator has opened the server's OAuth connection (`GRAAL_MCP_PUBLIC_URL`), the address
`/t/<locataire>/mcp` takes you through your tenant's SSO:

```bash
claude mcp add --transport http graal https://mcp.example.com/t/<locataire>/mcp
```

On first use, Claude Code opens the browser on your tenant's sign-in page. In claude.ai, add a
custom connector with the same address.

## 4. An agent under a service account (application token)

```bash
TOKEN=$(curl -s -X POST "https://sso.example.com/realms/<locataire>/protocol/openid-connect/token" \
  -d grant_type=client_credentials -d "client_id=$APP_ID" -d "client_secret=$APP_SECRET" \
  | jq -r .access_token)

claude mcp add --transport http graal https://mcp.example.com/mcp \
  --header "Authorization: Bearer $TOKEN"
```

Or, in an MCP client's configuration:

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

An access token expires (a few minutes, depending on your identity provider's setting): an automated
agent requests a new one before each session. For a read-only trial, add `?profile=read` to the
address: the session then exposes only the read tools.

## 5. Three requests, and the tools they use

**"Why did last night's `energy-quality` run fail?"**

```text
list_jobs            → find the job by its name
list_runs            → the latest run, its status
get_run_logs         → the log, by cursor
get_run_quality      → the quality checks report
```

The agent answers with the log line and the check at fault. It wrote nothing.

**"Create a job that aggregates sales by region, and schedule it every day at 6 am."**

```text
list_projects · list_instance_types · list_infrastructures
upload_code          → the script, sent as a library
create_job           → a type known to the contract (python)
run_job · get_run · get_run_logs → a first run, followed
schedule_job         → the cron 0 6 * * *
```

This one needs `Project Contributor`. If the agent cannot infer the instance type or the identity
from what the platform knows, the tool stops and names the human action expected instead of making
something up.

**"Document the `ventes` table and classify its columns."**

```text
search_catalog · get_table · preview_table
set_table_description
set_column_classification
```

These writes require the edit right on the catalog; the table owner is notified.

## 6. Find what the agent did

- every job it created carries the labels `graal.systems/created-by: agent` and
  `graal.systems/agent: agent-mcp`; every run it started carries the initiator `agent-mcp`;
- every write pushes a notification to the project owner and lights the "Agent" badge in the
  console;
- the audit log ties every action to its actor:

```bash
graalctl api /audit/actions -q actor=AGENT -q limit=20
```

To take control away from the agent: revoke its assignment (or delete the application). Its tokens
stop being valid when they expire.

## What the agent cannot do, by design

- **nothing destructive by default**: the seven tools that cancel or delete are only registered on a
  local server where the operator sets `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`;
- deleting a project, a job, a workflow, a secret or a table remains a human action;
- no secret value ever leaves a tool, and no tool accepts one as an argument.

And one point that matters: **what the tools return goes through your client's language model**. If
that model is hosted by a third party, choose the projects open to the agent accordingly (see
[Sovereignty and architecture](/en/docs/data-platform/sovereignty)).

## Pitfalls

| Symptom                                      | Cause                                                                                         |
| -------------------------------------------- | --------------------------------------------------------------------------------------------- |
| `401` after a few minutes                    | The access token has expired: request a new one, or go through OAuth (step 3)                |
| `404` on `/t/<locataire>/mcp`                | The OAuth connection is not open on this server                                               |
| The agent sees the projects but writes nothing | Read-only role, or session opened with `?profile=read`                                      |
| `cancel_run` does not exist for the agent    | Intended: destructive tools are closed by default                                             |
| `feature_disabled` error                     | The feature is turned off on the installation: the agent must not retry                       |

## Going further

- [AI agents (MCP)](/en/docs/data-platform/mcp): the 144 tools, the authentication modes, the
  configuration
- [Roles and permissions](/en/docs/data-platform/roles-and-permissions)
- [The two products](/en/docs/products): graal Agentic Platform's agents operate the Data Platform
  through this server, under human approval
