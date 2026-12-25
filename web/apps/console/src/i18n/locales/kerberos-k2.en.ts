// SPDX-License-Identifier: Apache-2.0
import type { kerberosK2Fr } from './kerberos-k2.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/**
 * English texts of the Kerberos realms and identities (ADR 0114, lot K2, PR 4 of the K2/K3 plan). Same keys as
 * `kerberos-k2.fr.ts`.
 */
export const kerberosK2En: DeepStrings<typeof kerberosK2Fr> = {
  tabs: { kdc: 'Managed KDC', realms: 'Realms' },
  reasons: {
    realms: {
      title: 'Kerberos realms not served',
      description:
        'This graal installation does not serve Kerberos realms yet (feature “kerberos.realms”). They come with the lot K2 update.',
    },
    identities: {
      title: 'Kerberos identities not served',
      description:
        'This graal installation does not serve Kerberos identities yet (feature “kerberos.identities”). They come with the lot K2 update.',
    },
    clusterSecret: {
      title: 'Cluster Secret unavailable',
      description:
        'This installation cannot check where the Secret of a “Cluster Secret” identity lives (feature “kerberos.identity.cluster-secret”). Nothing was created.',
    },
    kdc: {
      title: 'Managed KDC not available',
      description:
        'The managed KDC of your organisation has no image on this installation, or its NetworkPolicies are turned off: a “managed KDC” identity cannot be served.',
    },
    unknown: {
      title: 'Feature unavailable',
      description: 'This Kerberos feature is not available on this installation.',
    },
  },
  codes: {
    KERBEROS_REALM_NOT_FOUND: 'This realm no longer exists in your organisation.',
    KERBEROS_REALM_ALREADY_EXISTS:
      'Your organisation already declares a realm of this name, or it is the realm of its managed KDC.',
    KERBEROS_REALM_INVALID:
      'Realm refused: name, KDCs, encryption types, domain_realm, capaths or lifetimes not admitted (the realm of the managed KDC is not edited here).',
    KERBEROS_REALM_IN_USE:
      'A Kerberos identity still designates this realm: delete it or change its realm first.',
    KERBEROS_IDENTITY_NOT_FOUND: 'This identity no longer exists in the project.',
    KERBEROS_IDENTITY_ALREADY_EXISTS: 'The project already has an identity of this name.',
    KERBEROS_IDENTITY_INVALID:
      'Identity refused: a field is missing for this source, the secret is not bound to the project or lacks its label, the keytab has no AES key for this principal, or your organisation has no managed KDC.',
    KERBEROS_IDENTITY_IN_USE: 'A connection still designates this identity: change its Kerberos mode first.',
  },
  forbidden: 'You are not allowed to do this (organisation or project administrator required).',
  realms: {
    title: 'Kerberos realms',
    help: 'The realms of the KDCs your runs reach (Active Directory, MIT, FreeIPA): their KDCs, encryption types, domains and trust paths. A realm name is unique within your organisation only.',
    new: 'Declare a realm',
    search: 'Search a realm',
    empty: {
      title: 'No realm declared',
      description:
        'Declare the realm of your directory (AD.EXAMPLE.COM) so that the Kerberos identities of your projects authenticate against it.',
    },
    columns: {
      name: 'Realm',
      kdcs: 'KDCs',
      enctypes: 'Encryption',
      domainRealm: 'Domains',
      lifetimes: 'Lifetimes',
      origin: 'Origin',
    },
    managed: 'Managed',
    declared: 'Declared',
    managedNote: 'Projection of the managed KDC, read-only.',
    managedLink: 'See the managed KDC',
    managedLinkLabel: 'See the managed KDC of realm {{name}}',
    defaultEnctypes: 'AES (default)',
    defaultLifetime: 'KDC default',
    lifetimeTicket: 'ticket {{value}}',
    lifetimeRenew: 'renewable {{value}}',
    edit: 'Edit',
    editLabel: 'Edit realm {{name}}',
    remove: 'Delete',
    removeLabel: 'Delete realm {{name}}',
    removeTitle: 'Delete realm {{name}}?',
    removeConfirm:
      'Runs will no longer reach its KDCs. An identity that still designates it blocks the deletion.',
    removed: 'Realm {{name}} deleted',
    created: 'Realm {{name}} declared',
    saved: 'Realm {{name}} saved',
    form: {
      createTitle: 'Declare a Kerberos realm',
      editTitle: 'Edit realm {{name}}',
      description: 'AES only; lifetimes in seconds, 300 at least. The name never changes once declared.',
      name: 'Realm name',
      nameHelp: 'Upper case (AD.EXAMPLE.COM). Never GRAAL, *.GRAAL nor the realm of the managed KDC.',
      kdcs: 'KDCs',
      kdcsHelp: '1 to 5 “host” or “host:port” (88 by default), reached over TCP only.',
      enctypesHelp: 'Encryption types the run asks and accepts; none ticked: the two AES SHA-1 by default.',
      enctypes: {
        'aes256-cts-hmac-sha1-96': 'aes256-cts-hmac-sha1-96',
        'aes128-cts-hmac-sha1-96': 'aes128-cts-hmac-sha1-96',
        'aes256-cts-hmac-sha384-192': 'aes256-cts-hmac-sha384-192',
        'aes128-cts-hmac-sha256-128': 'aes128-cts-hmac-sha256-128',
      },
      domainRealm: 'Service domains',
      domainRealmHelp:
        'Hosts (namenode.ad.example.com) and DNS suffixes (.ad.example.com) whose services belong to this realm ([domain_realm]).',
      capaths: 'Trust paths',
      capathsHelp: 'For each target realm, the intermediate realm, or “.” for a direct trust ([capaths]).',
      capathsTarget: 'Target realm',
      capathsVia: 'Through',
      ticketLifetime: 'Ticket lifetime (s)',
      renewLifetime: 'Renewable lifetime (s)',
      lifetimeHelp: 'In seconds, 300 at least; empty: the KDC’s.',
      descriptionField: 'Description',
      submit: 'Declare',
      problems: {
        nameFormat: 'Upper-case letters, digits, “.”, “_” and “-”, without a dot at either end.',
        nameReserved: 'Reserved name: GRAAL and *.GRAAL belong to the platform.',
        nameManaged: 'This is the realm of the managed KDC: it is already there, read-only.',
        nameTaken: 'A realm of this name is already declared.',
        kdcsMax: 'Five KDCs at most.',
        kdc: '“{{value}}” is not a host or host:port.',
        domain: '“{{value}}” is neither a host nor a DNS suffix (.example.com).',
        capathTarget: 'Row {{row}}: the target realm is upper case (AD.EXAMPLE.COM).',
        capathVia: 'Row {{row}}: an upper-case realm, or “.”.',
        capathDuplicate: 'Row {{row}}: this target realm is already listed.',
        lifetime: 'A whole number of seconds, 300 at least.',
      },
    },
  },
  identities: {
    title: 'Kerberos identities',
    subtitle: 'The principals the runs of {{project}} authenticate as, and where their key comes from.',
    subtitle_unnamed:
      'The principals the runs of this project authenticate as, and where their key comes from.',
    new: 'New identity',
    newTitle: 'New Kerberos identity',
    newSubtitle:
      'A principal, its realm and the source of its key. No secret value goes through here: a keytab or a password stays in a platform secret.',
    search: 'Search an identity',
    empty: {
      title: 'No Kerberos identity',
      description:
        'A Kerberised HDFS, Hive metastore or Kafka connection designates the identity its runs authenticate as.',
    },
    columns: {
      name: 'Name',
      principal: 'Principal',
      realm: 'Realm',
      source: 'Source',
      kvno: 'kvno',
      expires: 'Expiry',
    },
    sources: {
      keytab: 'Keytab',
      password: 'Password',
      clusterSecret: 'Cluster Secret',
      managed: 'Managed KDC',
    },
    sourceHelp: {
      keytab: 'A base64 keytab in a platform secret, read by graal at write time (kvno, encryption types).',
      password:
        'The password of a service account, in a platform secret. A wrong password fails the run without retry, so that the account is not locked.',
      clusterSecret:
        'The keytab, or HDFS delegation tokens, stay in a Secret of your cluster that graal never reads; the runs execute on that infrastructure only.',
      managed: 'The principal of the project in the managed KDC of your organisation: graal holds its key.',
    },
    sourceLabel: 'Key source',
    expiry: {
      expired: 'Expired',
      soon: 'Expires soon',
      none: 'Not declared',
    },
    managedRealm: 'Realm of the managed KDC',
    form: {
      name: 'Name',
      nameHelp: 'Unique in the project: lower case, digits, “-” and “_”.',
      principal: 'Principal',
      principalHelp: 'name[/instance]@REALM, as the directory knows it (svc-graal@AD.EXAMPLE.COM).',
      realm: 'Realm',
      realmHelp: 'A declared realm of your organisation (“Realms” tab of Kerberos).',
      noRealm: 'No realm declared: an organisation administrator declares it in Kerberos → Realms.',
      keytabSecret: 'Keytab secret',
      keytabSecretHelp:
        'A project secret labelled graal.systems/kerberos-keytab=true (and graal.systems/kerberos-realm=<REALM>).',
      passwordSecret: 'Password secret',
      passwordSecretHelp:
        'A project secret labelled graal.systems/kerberos-password=true (and graal.systems/kerberos-realm=<REALM>).',
      noSecret: 'No project secret carries the label {{label}}: create it in Secrets.',
      infrastructure: 'Infrastructure',
      infrastructureHelp:
        'The namespace of this infrastructure holds the Secret; the runs of the identity run there, and only there. You need the right to edit it (/infrastructure/edit).',
      infrastructureOption: '{{name}} — namespace {{namespace}}',
      infrastructureOptionUntrusted: '{{name}} — namespace {{namespace}} (untrusted)',
      infrastructureOptionNamed: '{{name}}',
      infrastructureOptionNamedUntrusted: '{{name}} (untrusted)',
      noInfrastructure:
        'No private Kubernetes infrastructure with a namespace of its own: an administrator registers it in Resources → Infrastructures.',
      infrastructureRefused: 'Not offered: {{list}}.',
      infrastructureRefusedItem: '{{name}} ({{reason}})',
      infrastructureRefusals: {
        notKubernetes: 'not a Kubernetes cluster',
        shared: 'shared between organisations',
        noNamespace: 'no namespace of its own',
      },
      secretName: 'Secret name',
      secretNameHelp:
        'The Kubernetes Secret of the namespace, created by you (kubectl create secret). Never a name graal creates (…-run-credentials, …-pull, kdc-…).',
      secretKey: 'Secret key',
      secretKeyHelp: 'The key of the Secret that holds the keytab, or the token file from hdfs fetchdt.',
      content: 'Content',
      contents: { keytab: 'Keytab', 'delegation-token': 'Delegation tokens (HDFS only)' },
      kvno: 'Declared kvno',
      kvnoHelp:
        'Optional, declared: the key version held by the Secret. graal never reads the keytab, so it does not check it.',
      expiresAt: 'Declared expiry',
      expiresAtHelp: 'Optional, YYYY-MM-DD: displayed only, graal does not enforce it.',
      managedPrincipal: 'Assigned principal: {{principal}}',
      managedNoKdc:
        'Your organisation has no managed KDC: an administrator creates it in Kerberos → Managed KDC.',
      submit: 'Create the identity',
      created: 'Identity {{name}} created',
      problems: {
        name: 'Lower case, digits, “-” and “_” (63 at most), starting with a letter or digit.',
        principal: 'name[/instance]@REALM expected.',
        principalRealm: 'The principal must end with @{{realm}}, the chosen realm.',
        date: 'A YYYY-MM-DD date.',
        kvno: 'A positive integer.',
        secretName: 'A Kubernetes Secret name: lower case, digits, “-” and “.” (253 at most).',
        secretNameReserved:
          'This is a name graal creates (Secret of a run, pull secret, warehouse, KDC): designate a Secret of yours.',
        secretKey: 'A Secret key: letters, digits, “-”, “_” and “.” (253 at most).',
      },
      /** The NAMED refusals of the server (`identity-refusals.ts`), shown under their field. */
      refusals: {
        secretNameReserved:
          'Refused by the server: this is the name of a Secret graal creates. Designate a Secret of yours.',
        secretName: 'Refused by the server: this is not a Kubernetes Secret name.',
        secretNameRequired: 'The Secret name is required for this source.',
        secretKey: 'Refused by the server: this is not a Kubernetes Secret key.',
        secretKeyRequired: 'The Secret key is required for this source.',
        content: 'The content is a keytab or delegation tokens.',
        kvno: 'The declared kvno is a positive integer.',
        runNamespace:
          'The namespace of this infrastructure is the run namespace of the platform: a Secret there never carries an identity.',
        systemNamespace: 'The namespace of this infrastructure is the platform’s or a system namespace.',
        sharedNamespace:
          'Another infrastructure of the same cluster names this namespace: its runs would mount your Secrets too. Give this infrastructure a namespace of its own.',
        noNamespace: 'This infrastructure has no namespace of its own.',
        shared: 'This infrastructure is shared between organisations: choose a private infrastructure.',
        notKubernetes: 'This infrastructure is not a Kubernetes cluster.',
        infrastructureUnknown: 'This infrastructure does not exist in your organisation.',
        infrastructureRequired: 'Choose the infrastructure whose namespace holds the Secret.',
        infrastructureForbidden:
          'You need the right to edit this infrastructure (/infrastructure/edit) to designate a Secret there.',
        realmManaged: 'This is the realm of the managed KDC: choose the “Managed KDC” source.',
        realmUnknown: 'This realm no longer exists in your organisation.',
        principalRealm: 'Refused by the server: the principal is not of the chosen realm.',
        noSecretId: 'A “Cluster Secret” identity designates no platform secret.',
      },
      /** Summary of the operations guide `docs/guides/kerberos-keytab-on-premises.md`, cluster side. */
      guide: {
        title: 'Cluster side: before creating the identity',
        namespace:
          'A namespace under PSA restricted, for this infrastructure only. Put ONLY the keytabs and tokens meant for graal in it: whoever can create a pod there can mount any Secret of the namespace. One namespace per trust boundary.',
        role: 'The Role of the kubeconfig account has no get, list or watch on Secrets: graal never reads them (create and delete stay, for the Secrets of a run). On a Cilium cluster, add ciliumnetworkpolicies.',
        secret: 'Create the keytab Secret yourself, without going through graal:',
        tokens:
          'Delegation tokens (HDFS only): fetch them with your own ticket, then create the file. graal does not renew them; the principal of the identity is only declared.',
        commandSecret: 'Keytab',
        commandTokens: 'Delegation tokens',
      },
    },
    detail: {
      tabs: { summary: 'Summary', definition: 'Definition' },
      enctypesObserved: 'Observed encryption types',
      kvnoObservedAt: 'kvno observed',
      secret: 'Secret',
      infrastructure: 'Infrastructure',
      secretName: 'Cluster Secret',
      content: 'Content',
      declared: 'declared, not verified',
      owner: 'Owner',
      updated: 'Updated',
      usedBy: 'Connections',
      noConnection: 'No connection designates it.',
      remove: 'Delete',
      removeTitle: 'Delete identity {{name}}?',
      removeConfirm: 'Connections that still designate it block the deletion.',
      removed: 'Identity {{name}} deleted',
      saved: 'Identity {{name}} saved',
    },
  },
  connection: {
    identity: 'Kerberos identity',
    identityHelp: 'The project identity the runs authenticate as; its realm gives the KDCs.',
    identityKafkaHelp: 'Required for Kafka: an external broker is declared in SASL GSSAPI only.',
    identityNone: 'None (simple authentication)',
    identityTokens: '{{label}} (delegation tokens, HDFS only)',
    identityTokensHdfsOnly:
      'This identity carries Hadoop delegation tokens: it serves an HDFS connection only.',
    identitiesUnavailable: 'Kerberos identities unavailable on this installation: use the legacy mode.',
    legacy: 'Legacy mode (principal, KDCs and keytab on the connection)',
    legacyHelp:
      'Deprecated: accepted for all of v1. Convert it into a Kerberos identity from the connection page.',
    manage: 'Kerberos identities of the project',
    create: 'Create a Kerberos identity',
    hint: 'HDFS, Hive metastore and Kafka authenticate as a Kerberos identity of the project.',
    summaryIdentity: 'Kerberos identity',
    summaryLegacy: 'Legacy mode',
    summaryManaged: 'Managed KDC (legacy mode)',
    convert: {
      action: 'Convert to an identity',
      title: 'Convert {{name}} into a Kerberos identity',
      description:
        'graal creates the identity with the principal, realm and keytab of the connection, then the connection designates it. Nothing is lost: the keytab stays the same secret.',
      name: 'Identity name',
      realmExisting: 'Realm {{realm}}: already declared.',
      realmNew: 'Realm {{realm}}: will be declared with KDCs {{kdcs}} (organisation administrator).',
      sourceKeytab: 'Source: keytab of the connection secret.',
      sourceManaged: 'Source: managed KDC of your organisation.',
      submit: 'Convert',
      done: '{{name}} now designates identity {{identity}}',
    },
  },
};
