// SPDX-License-Identifier: Apache-2.0
import type { datastoresFr } from './datastores.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/** Managed non-SQL data stores (ADR 0120): the same keys as `datastores.fr.ts`. */
export const datastoresEn: DeepStrings<typeof datastoresFr> = {
  title: 'Storage',
  subtitle:
    'Data stores managed by graal beyond SQL: graph (Neo4j), vectors (Qdrant, Milvus) and search (OpenSearch), deployed on an infrastructure of your organisation.',
  new: 'New data store',
  searchPlaceholder: 'Search a data store…',
  empty: {
    title: 'No data store',
    description:
      'Create a graph, vector or search store: graal deploys it and creates its connection in the project.',
  },
  columns: {
    name: 'Name',
    engine: 'Engine',
    family: 'Family',
    status: 'Status',
    replication: 'Replication',
    instanceType: 'Instance type',
    project: 'Project',
    updated: 'Updated',
  },
  families: {
    graph: 'Graph',
    vector: 'Vectors',
    search: 'Search',
    unknown: 'Unknown',
  },
  statuses: {
    running: 'Running',
    starting: 'Starting',
    degraded: 'Degraded',
    stopped: 'Stopped',
    failed: 'Failed',
    unknown: 'Unknown',
  },
  engines: {
    neo4j: 'Neo4j',
    milvus: 'Milvus',
    qdrant: 'Qdrant',
    opensearch: 'OpenSearch',
    ecphoria: 'Ecphoria',
  },
  engineHelp: {
    neo4j:
      'Graph database. Community: one instance; Enterprise (licence brought): a cluster of 3 to 7 servers.',
    milvus: 'Vector database in standalone mode, one replica in v1.',
    qdrant: 'Vector database: Raft peers and a replication factor for collections.',
    opensearch: 'Search and vector engine: one node, or a cluster of three nodes or more.',
    ecphoria:
      'Agent memory: hybrid (lexical and vector) search, dated facts, REST API authenticated by keys. One node, or 3 Raft voters or more.',
  },
  editions: {
    community: 'Community',
    enterprise: 'Enterprise (licence brought)',
  },
  unavailable: {
    disabled: 'Disabled by the platform.',
    notImplemented: 'Not available on this installation yet.',
    imageNotPinned:
      'The engine image is not pinned by this installation’s operator: creation answers 501 until graal.datastore.<engine>.image is set to an image by digest, from an allowed registry. No image ships by default.',
    other: 'Unavailable: {{reason}}',
  },
  replicationShort: '{{replicas}} × · {{copies}} cop(ies)',
  replicationLong: '{{replicas}} replica(s), {{copies}} copy(ies) of the data',
  form: {
    title: 'New data store',
    subtitle:
      'graal deploys the engine in the namespace of an infrastructure of your organisation, draws its accounts and creates its connection in the project.',
    create: 'Create the data store',
    created: 'Data store “{{name}}” created: it is starting.',
    noInfrastructure: 'No infrastructure can host a managed data store.',
    replicaOption_one: '{{count}} replica',
    replicaOption_other: '{{count}} replicas',
    copyOption_one: '{{count}} copy',
    copyOption_other: '{{count}} copies',
    steps: {
      engine: 'Engine',
      options: 'Engine options',
      optionsHelp:
        'Ecphoria: index (fixed at creation) and access (keys by fingerprint, external clients). Other engines have nothing to set here.',
      engineHelp:
        'The engines the platform allows for your organisation; the others stay visible, with their reason.',
      placement: 'Placement',
      placementHelp: 'Where the data store runs, with which resources and which volume per replica.',
      replication: 'Replication',
      replicationHelp: 'Bounded by the platform policy. Every replica counts in the run quotas.',
      review: 'Review',
      reviewHelp: 'Check the data store and its cost before creating it.',
    },
    fields: {
      engine: 'Engine',
      edition: 'Edition',
      editionHelp:
        'Enterprise is offered only once the platform has attested the licence of your organisation.',
      name: 'Name',
      project: 'Project',
      projectHelp:
        'The project receiving the managed connection of the data store: its jobs bind it to read and write.',
      description: 'Description',
      labels: 'Labels',
      infrastructure: 'Infrastructure',
      infrastructureHelp:
        'Only trusted Kubernetes infrastructures private to your organisation, with their own namespace, host a managed data store.',
      instanceType: 'Instance type',
      instanceTypeHelp: 'CPU and memory of EACH replica, among the types allowed on {{name}}.',
      storageSize: 'Volume per replica',
      storageSizeHelp: 'A Kubernetes quantity (10Gi, 500Mi, 1Ti). Empty: 10Gi.',
      storageClass: 'Storage class',
      storageClassHelp:
        'Class of the persistent volume: Ceph storage (RBD, csi-rbd-sc on the platform), never a local disk.',
      replicas: 'Replicas',
      replicasHelp:
        'Members of the cluster rendered by graal: from {{min}} to {{max}}; forbidden values: {{forbidden}}.',
      copies: 'Copies of the data',
      copiesHelp:
        'Default replication factor of collections or indexes: {{max}} at most, and no more than the replicas.',
      copiesNone: 'This engine (or edition) does not replicate its data: one copy.',
    },
    noOptions: 'This engine has no option to set here: go to the next step.',
    noReplication: {
      neo4j: 'Neo4j Community runs as a single instance, without replication.',
      milvus: 'Milvus runs in standalone mode in v1: one replica, without replication.',
      default: 'This engine does not replicate its data here.',
    },
    errors: {
      engine: 'Choose an available engine.',
      edition: 'This edition is not allowed for your organisation.',
      replicasRange: 'Between {{min}} and {{max}} replicas.',
      replicasForbidden: '{{value}} replicas do not make a quorum for this engine.',
      copiesRange: 'Between 1 and {{max}} copies.',
      copiesAboveReplicas: 'No more copies than replicas ({{replicas}}).',
      server: 'Refused by the server: see the message above.',
    },
  },
  ecphoria: {
    immutableNote:
      'The vector provider and the lexical profile are fixed now: they can not be changed afterwards (the vector index depends on them). Keys and external clients stay editable.',
    fingerprintHelp:
      'A client key is declared by its SHA-256 fingerprint, never by the secret: compute it with  {{command}}  (the secret stays with the client). The platform never holds an external client’s key.',
    immutable:
      'The vector provider, model, dimension and lexical profile can not be changed after creation: the vector index already built depends on them.',
    save: 'Save keys and clients',
    restartNote:
      'Saving re-renders the keys Secret and the network policy of the store, then restarts its pods once; saving with no change restarts nothing.',
    noKeys: 'No client key declared.',
    noClients: 'No external client declared.',
    fields: {
      provider: 'Vector provider',
      providerHelp: 'Who computes the vectors; “none”: lexical search only.',
      lexical: 'Lexical profile',
      lexicalHelp: 'How texts are analysed for lexical search.',
      model: 'Model',
      modelHelp: 'Left empty: the engine’s own model.',
      dimension: 'Dimension',
      dimensionHelp: 'An integer from 1 to {{max}}; empty: the engine’s own.',
      providerUrl: 'Provider address',
      providerUrlHelp: 'http(s); the store opens its egress to the port of this address only.',
      clientKeys: 'Client keys',
      clientKeysHelp:
        'Name, role and SHA-256 fingerprint (64 hexadecimal characters) of each key the store accepts. To get the fingerprint: {{command}}',
      externalClients: 'External clients',
      externalClientsHelp:
        'Pods of other namespaces admitted on the client port of the store: the namespace and pod labels (key=value, comma-separated); labels are required.',
    },
    columns: {
      keyName: 'Key name',
      keyRole: 'Key role',
      fingerprint: 'SHA-256 fingerprint',
      namespace: 'Namespace',
      podLabels: 'Pod labels',
    },
    providers: {
      none: 'None (lexical only)',
      ollama: 'Ollama',
      openai_compatible: 'OpenAI-compatible',
      local: 'Local (in the engine)',
    },
    lexicalProfiles: { default: 'Default', multilingual: 'Multilingual' },
    roles: { reader: 'Read', writer: 'Write', service: 'Service', admin: 'Administration' },
    secrets: {
      title: 'Available secrets',
      help: 'Names only, never values. A job binds the read key (role “source”) or the write key (role “destination”) through a connection binding; the administration key is never bindable.',
      read: 'Read-only key — bindable by a job (source role, /datastore/read right)',
      write: 'Write key — bindable by a job (destination role, /datastore/edit right)',
      admin: 'Administration key — held by the platform, never bindable',
    },
    errors: {
      provider: 'Unknown provider.',
      lexical: 'Unknown lexical profile.',
      dimension: 'An integer from 1 to {{max}}.',
      providerUrl: 'An http(s) address with no whitespace or quote.',
      providerUrlRequired: 'This provider needs its address.',
      tooManyKeys: 'At most {{max}} keys.',
      keyName:
        'Key {{row}}: a name of 1 to 63 lowercase letters, digits, “-” or “_”, starting and ending with a letter or digit.',
      keyDuplicate: 'Key {{row}}: the name “{{name}}” is already used.',
      keyRole: 'Key {{row}}: unknown role.',
      fingerprint:
        'Key {{row}}: the fingerprint is the SHA-256 of the secret, 64 lowercase hexadecimal characters (never the secret).',
      tooManyClients: 'At most {{max}} external clients.',
      namespace:
        'Client {{row}}: invalid namespace (lowercase letters, digits and “-”, 63 characters at most).',
      podLabels:
        'Client {{row}}: pod labels are required, as key=value,key=value (an empty selector would open the whole namespace).',
      podLabelsMax: 'Client {{row}}: at most {{max}} labels.',
    },
  },
  cost: {
    title: 'Cost',
    formula_one: '{{count}} replica × {{instanceType}} ({{perReplica}}) = {{total}}',
    formula_other: '{{count}} replicas × {{instanceType}} ({{perReplica}}) = {{total}}',
    unknownInstance_one: '{{count}} replica × {{instanceType}} (size unknown to the catalogue)',
    unknownInstance_other: '{{count}} replicas × {{instanceType}} (size unknown to the catalogue)',
    storage_one: 'Volume: {{count}} × {{storageSize}} = {{total}}',
    storage_other: 'Volume: {{count}} × {{storageSize}} = {{total}}',
    quota:
      'Every replica counts in the run quotas of the organisation (vCPU and memory); a stopped data store no longer does.',
  },
  power: {
    start: 'Start',
    stop: 'Stop',
    starting: '“{{name}}” is starting.',
    stopping: '“{{name}}” is stopping: its volumes are kept.',
    startFailed: 'Start refused',
    stopFailed: 'Stop refused',
  },
  delete: {
    action: 'Delete',
    title: 'Delete “{{name}}”?',
    description:
      'The data store, its managed connection and its accounts go. Its volumes are kept, unless you tick the box.',
    purge: 'Delete the volumes too',
    purgeHelp: 'The data is erased, with no way back.',
    confirmName: 'Type “{{name}}” to confirm',
    confirm: 'Delete the data store',
    confirmPurge: 'Delete the data store and its data',
    deleted: 'Data store “{{name}}” deleted, volumes kept.',
    purged: 'Data store “{{name}}” and its data deleted.',
  },
  detail: {
    saved: 'Data store saved.',
    tabs: {
      summary: 'Summary',
      access: 'Access',
      clients: 'Keys and clients',
      scale: 'Replication',
      logs: 'Logs',
      inspect: 'Contents',
      definition: 'Definition',
    },
    identifier: 'Identifier',
    version: 'Version',
    connection: 'Managed connection',
    noConnection: 'Not created yet',
    replicationFactor: 'Replication factor (collections)',
    owner: 'Owner',
    created: 'Created',
    updated: 'Updated',
    credentialsNote:
      'graal draws two accounts, both held by the platform: a read-only one, handed to jobs whose identity can read the data store, and a write one, handed to those that can edit it. Neither is shown nor readable as a secret.',
    credentialsNoteCommunity:
      'Neo4j Community has a single account, held by the platform: it is handed only to jobs whose identity can edit the data store, even to read. No secret is shown.',
  },
  endpoints: {
    title: 'Addresses',
    description: 'Reachable inside the cluster only, over TLS on the certificate of the data store.',
    name: 'Name',
    protocol: 'Protocol',
    address: 'Host and port',
    url: 'URL',
    empty: {
      title: 'No address',
      description: 'Addresses appear once the data store is deployed.',
    },
  },
  certificate: {
    title: 'Certificate',
    help: 'Self-signed certificate of the data store (public), to pin by a client reaching it over TLS.',
    label: 'PEM',
    none: 'No certificate yet: it is set at deployment.',
  },
  scale: {
    submit: 'Scale',
    noScaleDown:
      'Scaling down is not proven for this engine yet: only values equal to or above the current replicas are offered.',
    quota: 'Scaling up goes through the run quotas; the new replica joins the running cluster.',
  },
  logs: {
    empty: 'No log line yet.',
  },
  inspect: {
    title: 'Contents',
    description: 'Collections, indexes or labels, read with the read-only account.',
    summary_one: '{{count}} object, read in {{elapsed}} ms.',
    summary_other: '{{count}} objects, read in {{elapsed}} ms.',
    summaryTruncated_one: '{{count}} object (list truncated), read in {{elapsed}} ms.',
    summaryTruncated_other: '{{count}} objects (list truncated), read in {{elapsed}} ms.',
    searchPlaceholder: 'Search an object…',
    columns: {
      name: 'Name',
      kind: 'Kind',
      properties: 'Properties',
    },
    kinds: {
      collection: 'Collection',
      index: 'Index',
      label: 'Label',
      relationship: 'Relationship',
      other: 'Other',
    },
    empty: {
      title: 'Empty data store',
      description: 'No collection, index or label yet.',
    },
  },
  policy: {
    title: 'Storage engines',
    subtitle:
      'Effective policy for the organisation {{tenant}}: allowed engines and replication bounds. Platform administrator only.',
    detailSubtitle: 'Default policy of the platform, and override for the organisation {{tenant}}.',
    columns: {
      engine: 'Engine',
      availability: 'Availability',
      replicas: 'Replicas min · default · max',
      copies: 'Max copies',
      capability: 'Engine capability',
      editions: 'Editions',
      scope: 'Scope',
    },
    capabilityShort: 'up to {{max}} replica(s), {{copies}} cop(ies)',
    availability: {
      available: 'Available',
      disabled: 'Disabled',
      notImplemented: 'Not served yet',
      imageNotPinned: 'Image not pinned',
      other: 'Unavailable',
    },
    scopes: {
      default: 'Platform default',
      tenant: 'Organisation override',
    },
    reason: 'Reason',
    tabs: {
      summary: 'Summary',
      tenant: 'Organisation {{tenant}}',
      default: 'Platform default',
    },
    capability: {
      maxReplicas: 'Replicas at most (engine)',
      forbidden: 'Forbidden values',
      copies: 'Copies',
      copiesUpTo: 'up to {{max}}',
      noCopies: 'no data replication',
      scaleDown: 'Scaling down',
      yes: 'Yes',
      no: 'No, not proven yet',
    },
    licence: {
      reference: 'Neo4j Enterprise licence',
      none: 'No attested licence',
      attestedBy: 'Attested by',
      attestedAt: 'Attested on',
      help: 'The attestation is a statement of the platform administrator (reference, author, date), not a technical check of the licence.',
    },
    notes: {
      tenant: 'This organisation has its own policy for this engine.',
      tenantInherited:
        'The organisation {{tenant}} follows the default policy: saving here creates its override, starting from the values in force.',
      default: 'The default policy applies to every organisation without an override.',
      defaultInherited:
        'The organisation {{tenant}} has its own policy: the form starts from the values in force for it, not from the default policy (the contract does not return it here).',
    },
    fields: {
      enabled: 'Engine enabled',
      enabledHelp:
        'Disabled, it stays visible at creation, greyed out, and creating it answers “feature unavailable”.',
      minReplicas: 'Replicas at least',
      defaultReplicas: 'Default replicas',
      maxReplicas: 'Replicas at most',
      maxReplicasHelp: 'The engine supports {{max}} at most; forbidden values: {{forbidden}}.',
      maxCopies: 'Copies at most',
      maxCopiesHelp: 'The engine supports {{max}} at most, and never more than the replicas.',
      community: 'Community edition allowed',
      enterprise: 'Enterprise edition allowed',
      enterpriseHelp: 'Requires a licence brought by the organisation (BYOL), attested below.',
      licenceReference: 'Reference of the Enterprise licence',
      licenceReferenceHelp: 'graal records who attests it and when. An attestation, not a technical check.',
    },
    errors: {
      min: 'At least 1.',
      capacity: 'The engine supports {{max}} at most.',
      belowMin: 'Not fewer than the replicas at least.',
      defaultRange: 'Between {{min}} and {{max}}.',
      forbidden: '{{value}} replicas do not make a quorum.',
      copies: 'Between 1 and {{max}}.',
      noEdition: 'Allow at least one edition.',
      licenceRequired: 'Enterprise requires the reference of the licence.',
      tooLong: '255 characters at most.',
    },
    saveTenant: 'Save for the organisation',
    saveDefault: 'Save the default',
    savedTenant: 'Policy of the organisation {{tenant}} saved.',
    savedDefault: 'Default policy saved.',
    reset: 'Back to the default',
    resetHelp: 'Removes the override of this organisation (and the licence attestation it carries).',
    resetDone: 'The organisation {{tenant}} follows the default policy again.',
    resetFailed: 'Removal refused',
  },
};
