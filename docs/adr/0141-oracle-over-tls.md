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
- **No wallet, no file.** The driver needs none for one-way TLS. It is always given a TLS context, in clear too:
  without one, it opens the wallet that a connect descriptor names. `verify`: the trust store of the JVM.
  `require`: any certificate.
- **The name check is the driver's** (`oracle.net.ssl_server_dn_match`, written out, weak match off). Measured
  with ojdbc 23.26.3: it accepts a DNS or IP subject alternative name, or the CN even when other names are
  listed; it refuses a CN equal to the service name. That CN tolerance is wider than pgjdbc's rule.
- **graal-api follows a redirect itself**, in clear too. A listener may answer with another address (a cluster
  does), in a whole connect descriptor, and the driver obeys all of it: any host, `127.0.0.1` included, but also a
  proxy, a program of this machine to start, a wallet to read, the number of attempts and the wait between them. So
  the driver dials one address of ours and is stopped there. Of the answer, graal-api takes the protocol, the host
  and the port, applies `DestinationPolicy` to them as to a declared host, and dials with its own words: same
  protocol, three redirects at most, the first eight addresses of a name once each, 30 seconds for the whole. The
  next address of a name is tried when the network or the listener said no, not when the database refused the
  password.
- **graal-api closes the sockets itself.** When a connection ends on a failure the driver did not foresee, such as a
  certificate nobody signed or an answer it cannot read, the driver reports it and leaves the socket open until the
  other side hangs up. It hands out no reference to that socket: graal-api reads it, by reflection, in the selector
  all of them share, and recognises it by the address object it gave. Should a version of the driver hide that
  selector, connections still open, and a warning says that the sockets of the failed ones stay.
- **Jobs get a URL, so they get the driver's default check.** `jdbc:oracle:thin:@tcps://…` cannot say "accept
  any certificate": a job under `require` still checks the chain on its own trust store, and fails on a
  self-signed certificate. It never goes in clear instead. The DSN variable starts with `tcps://`: with
  python-oracledb under SQLAlchemy, no URL parameter turns TLS on.

## Proof, and what it does not cover

`OracleTlsContainerTest` runs against Oracle Free 23 with a TCPS listener of its own, and asks the database which
protocol it sees. A second listener, in clear and over TLS, redirects to the first one. The image has `orapki` but
no Java to run it: the test builds the auto-login wallet with Oracle's PKI library (`oraclepki`, test scope, same
terms as ojdbc11) and copies it in. `OracleRedirectTest` plays hostile listeners to the real driver: what stops it
rests on the order in which the driver asks and reports, so a new version of it is checked there; the same test
counts the sockets still open after each kind of failure.

Not covered: client certificates, a private authority per connection, a real cluster behind a SCAN listener (its
node addresses must pass the destination rule: open their range with `graal.connections.allowed-cidrs`; the connect
data its listener adds, such as an instance name, is not used), a redirect received by python-oracledb or by a Spark
executor, a job run on a cluster, the native image.
