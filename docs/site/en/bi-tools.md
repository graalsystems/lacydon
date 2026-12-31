---
title: Connect a BI tool
description: 'Query the tables of the lake from a tool that speaks the Trino protocol, with a personal token and your own rights.'
---

BI tools, SQL clients and Python programs can query the tables of the lake. They speak the Trino client protocol to an
address of its own. You connect with a **personal token**, and you read what you may read in the console, no more.

## Before you start

- Your administrator has turned the SQL endpoint on. If it is off, the button **Connect a BI tool** does not appear
  on the SQL warehouses page.
- Your organization has a dedicated Trino that reads the lake, and you have the right to use it.
- You have a personal token with the lake query scope. Create it in your preferences.

## Settings

The button **Connect a BI tool** gives the values of your installation.

| Setting | Value |
|---|---|
| Host | the address of the SQL endpoint |
| Port | 443, with TLS |
| Catalog | `iceberg` |
| User name | anything; it is not used |
| Password | your personal token |

A client that sends a bearer token can send the personal token that way too.

**JDBC** (DBeaver and other Java tools):

```text
jdbc:trino://<host>:443/iceberg?SSL=true
```

**Python**:

```python
import os
import trino

connection = trino.dbapi.connect(
    host="<host>", port=443, http_scheme="https", catalog="iceberg",
    auth=trino.auth.BasicAuthentication("me", os.environ["GRAAL_TOKEN"]),
)
```

Do not put the token in a file that you share.

### What has been tried

| Client | Tried |
|---|---|
| Trino JDBC driver (436) | yes: metadata, queries, prepared statements, cancellation |
| Trino command line (483) | yes |
| Python client `trino`, with SQLAlchemy | yes |
| Apache Superset (6.0.0) | yes: schemas, tables, SQL Lab, a chart |
| DBeaver (26.3.1, with the Trino driver 484 it downloads) | yes: the tree of tables, column completion, queries, clear refusals |
| Tableau | no; its Trino connector uses the Trino JDBC driver |
| Power BI | no; it needs a Trino ODBC driver or a connector from its maker |

## Long prepared statements

A JDBC client sends a prepared statement back with every request, in a header of the request. A header has a limit, so
the endpoint refuses to prepare a statement that needs more than 6 KB once compressed, all the prepared statements of
a connection together. A long list of values in `IN (…)` can reach it. You then see:

```text
this statement is too long to be prepared through this endpoint (6 KB once compressed, all prepared statements
together): add explicitPrepare=false to the JDBC URL, or write fewer values
```

With `explicitPrepare=false`, the driver sends the statement in the body of the request, up to 100,000 characters:

```text
jdbc:trino://<host>:443/iceberg?SSL=true&explicitPrepare=false
```

## What the connection can do

It reads. It accepts queries, `SHOW CATALOGS`, `SHOW SCHEMAS`, `SHOW TABLES`, `SHOW COLUMNS`, `SHOW FUNCTIONS`,
`DESCRIBE`, `USE`, `EXPLAIN` and prepared statements of these, one statement at a time.

## What it refuses, and why

| Refused | Why |
|---|---|
| Any write (`INSERT`, `UPDATE`, `DELETE`, `CREATE`, `DROP`, `CALL`, `GRANT`…) | this door is for reading |
| `SHOW STATS`, `EXPLAIN ANALYZE` | they count rows that you may not read |
| Table functions, functions declared in a query | they can run what cannot be checked |
| `SET SESSION`, `SET ROLE`, session properties | the session decides what you may read |
| Transactions | use autocommit |
| The engine's web interface and query list | they show the queries of other people |

Figures about the run of a query (rows and bytes processed) are zero, `EXPLAIN` shows no estimate, and an error
gives its kind without the engine's internal details.

A table or a schema that does not exist answers what a table you may not read answers, `Access Denied: you may not
do this, or there is no such table for you`: check the spelling, then your rights.

## Limits

Your administrator can change these values:

- 10 statements running at once for a person, 50 for an organization.
- A statement runs for one hour at most.
- A statement that the tool stops asking about for five minutes is cancelled. A page that takes longer than that to be
  read ends the connection, on a slow link too.
- A password that is refused too often from one address is no longer checked for a minute.

These limits are fixed:

- A statement has 100,000 characters at most. A statement that takes more than five seconds to be checked, because it
  is nested very deeply, is refused.
- A row of more than 2 MB is not carried, nor a value nested more than 500 deep. The query ends there with an error,
  after the rows that come before it. Read fewer columns, or shorten the values in the query, for example with `substr`.
- The last page of a result can be asked again, by you only, for one minute. After that, run the query again.

## When a right is withdrawn

- A right on the data warehouse: the next page of a result is refused.
- A right on a table: the next query is refused. A query that is running goes to its end.
- A token that is revoked, or an account that is disabled: the connection is refused within a minute.

## When it does not work

| What you see | What to do |
|---|---|
| Authentication failed | check that the token has the lake query scope and has not expired |
| The engine does not ask graal for its access decisions | an administrator restarts the data warehouse |
| No data warehouse to use | ask for the right on the data warehouse, or create one |
| A table is missing from the list | you do not have the right to read it |
| Access denied, or no such table for you | check the name of each table in the query, then ask for the right to read it |

## For the administrator

In the chart, set `sqlEndpoint.enabled: true` and `api.personalTokens.enabled: true`: a personal token is the only
password that the endpoint accepts. Give the host name a DNS record. TLS is required, and the lake must be on the
Iceberg REST catalog (`trino.catalog.type: rest`). The chart refuses the endpoint without personal tokens or TLS.
Without the catalog, the endpoint does not start: its host answers 501, and the log of graal-api says why.

Each query that an engine takes is in the audit log, as a query of the console is: who, when, from which address, on
which data warehouse, and the identifier of the query. The text of the query is not kept. If you turn off the log of
reads, these lines stop too.

A query refused to you (a table you may not read or that does not exist, a data warehouse that is no longer yours)
leaves a line marked `DENIED`, with the identifier that your tool shows. It is written even when the log of reads is off.

Each line says which token was used: its `azp` column reads `personal-token:<token id>`. Find that id in the list of
your tokens to revoke the right one.

When the endpoint is on, every dedicated engine that reads the lake asks graal before each read. Restart the engines
that were created before. The settings are `sqlEndpoint.*` in the chart, or `graal.lake.sql-endpoint.*` in graal-api.
