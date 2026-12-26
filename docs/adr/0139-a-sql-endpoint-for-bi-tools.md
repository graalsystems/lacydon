# ADR 0139 — A SQL endpoint for BI tools

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `backend/app` (`system/api/sqlendpoint`,
`system/lake`), chart (`sqlEndpoint`), console.

## Context

BI tools and SQL clients speak the Trino client protocol with a user name and a password. Until now the lake was
read through graal's own screens and API only. The dedicated Trino of an organization is not published, and publishing
it would hand its accounts, its web interface and the query list of everyone to whoever reaches it.

Measured on Trino 483: the engine builds `nextUri` and `infoUri` from the `Host` header it receives; pages carry the
rows processed (which counts rows a filter hides) and errors carry stack traces; `PREPARE` answers with the statement
in a header, compressed when long.

## Decision

1. **graal-api relays the protocol on a host of its own** (`graal.lake.sql-endpoint`, off by default). Every request
   of that host ends in one filter: `POST /v1/statement`, `GET`/`DELETE` of the pages of a statement, `GET /v1/info`,
   and 404 for everything else. The same paths on any other host are untouched. TLS only.
2. **Who connects** is asked to `SqlEndpointAuthenticator`, a seam that personal tokens implement: the password, or a
   bearer token, stands for one person of one organization. The user name is never used. An accepted password is
   remembered for 30 seconds by default and a minute at most, never past what the answer says: the end of the token, or
   the moment its account must be checked again. Refused ones are counted per address.
3. **The client chooses nothing about who it is.** Headers to the engine are built from nothing, from a list of the
   harmless ones; the session user is the one graal gives that person (ADR 0133). Headers of the answers are filtered
   the same way.
4. **Only reads.** Each statement is parsed with the engine's grammar before it is sent; what is not listed is
   refused. The session may only read, and the engine asks graal before each table (ADR 0133): the classification is
   not the only barrier. An engine that does not ask is not served. The time a grammar takes has little to do with the
   length of a statement, so reading is bounded: five seconds for a statement and all the prepared ones that come with
   it, away from the threads that answer requests, one statement at a time for a person.
5. **Pages are rewritten as they stream**, one row held at a time: addresses become the endpoint's, `stats` are
   emptied, errors are replaced by their kind. Letting the engine write public addresses through `Host` was rejected:
   the page has to be rewritten anyway. A page that cannot go on is ended, not broken: the JDBC driver does not ask
   again for a page it has begun to read, and shows a cut one as an invalid answer. So a row leaves whole, the address
   of the next page leaves last, and an interrupted page ends with an error that says why.
6. **A statement belongs to who sent it.** A table in the database records owner, engine and state: any replica serves
   the next page, someone else's address answers 404, the right to the warehouse is checked again at each page, and
   limits hold across replicas. A statement nobody asks a page of is cancelled by the leader.
7. **The metadata a driver reads** (`system.jdbc`, `system.metadata`) is opened to readers only when the endpoint is
   on; the engine filters its rows through the same questions. `system.runtime` stays closed.
8. **A refusal or a failure is a Trino error** (HTTP 200 with `error`), not a 503: drivers retry a 503 and would hide
   the sentence. **The tables a statement names are asked about before it leaves**, as in the console (ADR 0131): the
   engine resolves names, columns and types before it asks for rights, and its errors would tell what a table holds to
   somebody who may not read it. The question is the one the engine asks afterwards (ADR 0133). A table or a schema that
   does not exist has the same answer as a refused one: same name, code and words, no position in the statement. The
   server's log keeps the engine's own name.
9. **A statement an engine takes leaves a line in the audit log**, before its answer leaves. The host is served before
   the security chain, so the filter that writes the log does not see it: the endpoint asks for the line. It is a read,
   under the same setting as the others, and it holds the engine's identifier of the query, not its text. A refusal
   leaves a line `DENIED`, 403, written even when reads are not logged, once, before the answer is complete: alone when
   the endpoint refuses a statement that no engine takes, a second one with the same reference when the engine refuses it.
   The endpoint does not know whether a table that may not be read exists: a missing one is a refusal too. A line that
   cannot be written does not fail the answer.

## What does not change

With the endpoint off, nothing does: same engine configuration, same access rules, no new route answers. The console's
query route accepts what it accepted.

## Consequences

- On, every dedicated engine that reads the lake asks graal-api, whatever `engine-decisions` says; an engine started
  before must be restarted.
- It needs personal tokens (ADR 0138), which are its passwords, and the Iceberg REST catalog, through which the engines
  read the lake. Without one of them it does not start: its host answers 501 and the log names what is missing. The
  chart refuses it without personal tokens, as without TLS.
- graal-api carries the result of every query of a BI tool.
- No spooled results, transactions, session properties, roles or writes.
- A right on the data warehouse that is withdrawn applies at the next page. A right on a table applies at the next
  query: the engine asks once for each table of a query, before it runs it. A revoked password works until the end of
  the authentication cache (30 seconds by default).
- A row of more than 2 MB, or nested more than 500 deep, is not carried: the query ends there, with an error that says so.
- A client gone before its first answer does not know the name of its query, and could not follow it. The query is
  cancelled and its place given back as soon as the engine has answered. Not before: the engine has the statement, and
  hanging up would be a way round the limits. The query is in the audit log like any other.
- Prepared statements travel in headers: the relay opens the compressed ones to judge them and hands them plain to the
  engine, which takes long headers. It refuses to let a client hold more than 6 KB of them (servers accept 8 KB of
  headers), and names the setting that avoids it. A client that sends more on its own is refused by the HTTP server,
  without a word of the protocol.
- A statement that is over answers one page only: its last one, to its owner, for one minute, so that a client whose
  connection broke while reading it can ask again. The right is checked then as at any page. A cancelled statement
  answers none, nor does one that the relay had to end.
