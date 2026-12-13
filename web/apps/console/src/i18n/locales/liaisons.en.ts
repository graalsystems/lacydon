// SPDX-License-Identifier: Apache-2.0
import type { connectionBindingsFr } from './liaisons.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/** English texts for the connections bound to a job (ADR 0109). Same keys as `liaisons.fr.ts`. */
export const connectionBindingsEn: DeepStrings<typeof connectionBindingsFr> = {
  field: 'Bound connections',
  help: 'Each run receives the elements of the connection as variables, under the chosen prefix: <PREFIX>_HOST, <PREFIX>_PASSWORD… A prefix containing “__” gives <PREFIX>__CREDENTIALS, the DSN dlt reads. Secret values go through the run Secret, if the identity of the job may read the secret of the connection. For an Ecphoria data store the role is the access mode: Source gets the read-only key (/datastore/read right), Destination the write key (/datastore/edit right); the administration key is never bound.',
  continuousHelp:
    'A continuous job does not receive its bound connections: its launch is refused while it has any.',
  columns: {
    connection: 'Connection',
    role: 'Role',
    prefix: 'Prefix',
  },
  prefixPlaceholder: 'SOURCE_PG',
  roles: {
    source: 'Source',
    destination: 'Destination',
  },
  problems: {
    tooMany: 'At most 16 bound connections per job.',
    connectionRequired: 'Binding {{row}}: choose a connection.',
    roleInvalid: 'Binding {{row}}: choose a role, source or destination.',
    prefixInvalid:
      'Binding {{row}}: prefix in capitals, digits and “_”, starting with a letter, 48 characters at most.',
    prefixReserved:
      'Binding {{row}}: the prefix {{detail}} is reserved to the platform (GRAAL, AWS, SPARK, PYTHON…).',
    prefixDuplicate: 'Binding {{row}}: the prefix {{detail}} is already used in this job.',
    prefixOverlap:
      'Binding {{row}}: this prefix and {{detail}} extend one another, their variables would collide.',
    connectionUnknown: 'Binding {{row}}: this connection is not a connection of the project.',
    connectionUnsupported:
      'Binding {{row}}: a {{detail}} connection cannot be bound (databases, http, s3 and Ecphoria data stores only).',
    connectionIncomplete:
      'Binding {{row}}: the connection has no destination (host, base URL, bucket or data store).',
    envCollision:
      'Binding {{row}}: the variable {{detail}} is already set by the environment variables of the job.',
  },
  summary: {
    none: 'None',
    variables: 'Run variables',
    variablesOf: 'Variables of the binding {{prefix}}',
    secret: 'run Secret',
    file: 'mounted file',
    unknownType: 'Unknown connection type: the names show once the connection is visible.',
  },
  usedBy: {
    title: 'Used by',
    description:
      'The jobs of the project that bind this connection: each run receives its elements as variables, under the prefix of the job.',
    empty: 'No job of the project binds this connection.',
    partial: 'Only the first {{count}} jobs of the project are examined.',
    columns: {
      job: 'Job',
      role: 'Role',
      prefix: 'Prefix',
    },
  },
  graph: {
    sources: 'Inputs read',
    destinations: 'Outputs written',
    pill: '{{name}}, {{role}}, prefix {{prefix}}: open the connection',
    tooltipType: 'Type: {{type}}',
    tooltipRole: 'Role: {{role}}',
    tooltipPrefix: 'Run variables: {{variables}}',
    more: '+{{count}}',
    moreHint_one: '{{count}} more connection: {{names}}',
    moreHint_other: '{{count}} more connections: {{names}}',
    data: 'Data ({{count}})',
    dataHint:
      'The connections the steps read and write. Click a connection to highlight the steps that use it.',
    dataList: 'Connections of the workflow',
    reads_one: 'read by {{count}} step',
    reads_other: 'read by {{count}} steps',
    writes_one: 'written by {{count}} step',
    writes_other: 'written by {{count}} steps',
    highlight: 'Highlight the steps that use {{name}}',
    open: 'Open the connection {{name}}',
  },
};
