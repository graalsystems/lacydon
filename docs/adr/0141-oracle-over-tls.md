# ADR 0141 — Oracle over TLS

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `backend/app` (`system/sql`: `ExternalJdbc`,
`OracleTransport`; `OracleOptions`, the job bindings, Sqoop, database migrations), `lowcode`.

## Context

`ssl_mode` `require` and `verify` were refused for Oracle (ADR 0070: a TCPS listener and a wallet were out of
scope), while the low-code engine already accepted them. An organisation that forbids clear connections could not
use an Oracle database in a connection or a warehouse.

## Decision

- **Same meaning as for the other databases.** `disable` or absent: in clear, as before. `require`: `tcps`, the
  certificate is not looked at. `verify`: `tcps`, the chain is checked against the trust store of the JVM, and the
  name of the server against the certificate. No certificate authority is stored with a connection or a
  warehouse, for any database; Oracle does not get its own field.
- **No wallet, no file.** The driver needs none for one-way TLS. `require` passes a TLS context that accepts any
  certificate through the driver's connection builder; `verify` leaves the driver's own context.
- **The name check is the driver's** (`oracle.net.ssl_server_dn_match`, written out, weak match off). Measured
  with ojdbc 23.26.3: it accepts a DNS or IP subject alternative name, or the CN even when other names are
  listed; it refuses a CN equal to the service name. That CN tolerance is wider than pgjdbc's rule.
- **Every host the driver dials passes the destination rule**, in clear too. An Oracle listener may answer with a
  redirect; the driver followed it to any address, `127.0.0.1` included. The builder's host name resolver now
  applies `DestinationPolicy` and returns the addresses it checked. The driver itself refuses a redirect from
  `tcps` to `tcp`.
- **Jobs get a URL, so they get the driver's default check.** `jdbc:oracle:thin:@tcps://…` cannot say "accept
  any certificate": a job under `require` still checks the chain on its own trust store, and fails on a
  self-signed certificate. It never goes in clear instead. The DSN variable starts with `tcps://`: with
  python-oracledb under SQLAlchemy, no URL parameter turns TLS on.

## Proof, and what it does not cover

`OracleTlsContainerTest` runs against Oracle Free 23 with a TCPS listener of its own, and asks the database which
protocol it sees. The image has `orapki` but no Java to run it: the test builds the auto-login wallet with
Oracle's PKI library (`oraclepki`, test scope, same terms as ojdbc11) and copies it in. `OracleRedirectTest`
answers the real driver with redirect packets.

Not covered: client certificates, a private authority per connection, a RAC or SCAN listener (whose node
addresses must pass the destination rule: open their range with `graal.connections.allowed-cidrs`), a redirect
received by python-oracledb or by a Spark executor, a job run on a cluster.
