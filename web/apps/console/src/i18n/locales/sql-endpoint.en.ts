// SPDX-License-Identifier: Apache-2.0

/** "Connect a BI tool" (ADR 0139). Same shape as sql-endpoint.fr.ts. */
export const sqlEndpointEn = {
  button: 'Connect a BI tool',
  title: 'Connect a BI tool',
  description:
    'Query the tables of the lake from a tool that speaks the Trino protocol, under your own rights.',
  restartRequired: 'The data warehouse must be restarted before a tool can connect to it.',
  fields: { host: 'Host', port: 'Port', catalog: 'Catalog', user: 'User name', password: 'Password' },
  password: 'A personal token with the lake query scope.',
  tokensLink: 'Create one in your preferences',
  jdbcUrl: 'JDBC URL',
  tools: {
    dbeaver: 'DBeaver connects with the Trino JDBC driver: use the JDBC URL above.',
    powerBi: 'Power BI: needs a Trino ODBC driver or connector. Not tested.',
    tableau: 'Tableau: its Trino connector uses the Trino JDBC driver. Not tested.',
  },
  readOnly: 'The connection only reads. Writes, session settings and statistics are refused.',
};
