// SPDX-License-Identifier: Apache-2.0
import type { kerberosFr } from './kerberos.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/** English texts of the “Kerberos” screen and the member’s “Kerberos” card (ADR 0114, KG2e). Same keys as `kerberos.fr.ts`. */
export const kerberosEn: DeepStrings<typeof kerberosFr> = {
  title: 'Kerberos',
  subtitle:
    'The managed Kerberos KDC of your organisation: an isolated MIT KDC deployed by graal on your private infrastructure. Your runs authenticate against it, your services are kerberised against it, and your members get a ticket from it through their SSO.',
  unavailable: {
    title: 'Managed Kerberos not available',
    description:
      'This graal installation has no image for the managed KDC, or its NetworkPolicies are turned off. The platform administrator can enable it.',
  },
  codes: {
    KERBEROS_KDC_NOT_FOUND: 'Your organisation has no managed KDC.',
    KERBEROS_KDC_INVALID: 'Refused by the managed KDC (name, realm or principal not admitted).',
    KERBEROS_KDC_ALREADY_EXISTS: 'Your organisation already has a managed KDC.',
    KERBEROS_KDC_NOT_READY: 'The KDC does not serve this principal yet: its rolling restart is in progress.',
    KERBEROS_PRINCIPAL_NOT_FOUND: 'This principal no longer exists.',
    KERBEROS_SSO_USERS_DISABLED: 'Member tickets through SSO are turned off on this KDC.',
    KERBEROS_USER_NAME_INVALID:
      'No principal can be derived from this user name (lower case, digits, “.”, “_”, “-”).',
    KERBEROS_USER_NAME_TAKEN: 'This principal already belongs to another member.',
    KERBEROS_USER_REVOKED: 'This member was revoked by an administrator: no certificate is issued any more.',
    KERBEROS_USER_LIMIT: 'The KDC already serves 500 members, the ceiling of this release.',
    feature_disabled: 'The managed KDC is not available on this installation.',
  },
  create: {
    title: 'No managed KDC',
    description:
      'Create the KDC of your organisation: graal deploys it in the namespace of a private, trusted infrastructure, draws its root key and seals it in your vault. It is never shown.',
    infrastructure: 'Infrastructure',
    infrastructureHelp:
      'Only Kubernetes infrastructures that are trusted, private to your organisation and have a namespace of their own (not the run namespace) can host a KDC.',
    noInfrastructure: 'No infrastructure can host the KDC.',
    realm: 'Realm',
    realmHelp: 'Upper case, digits, “.” and “-”. Empty: {{realm}}.',
    realmInvalid: 'An upper-case realm: letters, digits, “.” and “-”, 63 characters at most.',
    submit: 'Create the KDC',
    done: 'KDC {{realm}} created: it is starting.',
    workloadUnsupported:
      'This infrastructure cannot host the KDC: it must be trusted, private to your organisation and have a namespace of its own, outside the run namespace.',
    workloadUnsupportedField: 'Infrastructure refused by the server for the KDC.',
  },
  summary: {
    title: 'KDC of your organisation',
    realm: 'Realm',
    state: 'State',
    infrastructure: 'Infrastructure',
    address: 'Address (inside the cluster)',
    help: 'State read from the cluster. Reached by the runs of your organisation, the pods marked as KDC clients and graal; it reaches nothing outside. Every change goes through a rolling restart, without outage.',
  },
  states: {
    running: 'Ready',
    starting: 'Starting',
    stopped: 'Stopped',
    failed: 'Failed',
    unknown: 'Unknown',
  },
  remove: {
    action: 'Delete the KDC',
    title: 'Delete the KDC {{realm}}?',
    confirm:
      'Its objects leave the cluster, its principals and its sealed root key are deleted: keytabs already issued stop working, and your kerberised runs fail. Member names stay frozen to their accounts.',
    done: 'KDC deleted.',
  },
  sso: {
    label: 'Member tickets through SSO',
    help: 'On: every member gets a ticket of this KDC from their workstation with the graal CLI (“graal kinit”), without a Kerberos password — a 5-minute PKINIT certificate signed by graal, a ticket of 8 hours at most.',
    enabled: 'Tickets through SSO turned on: the KDC is restarting progressively.',
    disabled: 'Tickets through SSO turned off: no certificate is issued any more.',
    onNote:
      'On. A ticket already issued stays valid until its end (8 hours at most), even after turning it off.',
    offNote: 'Off: no certificate is issued, member principals leave the KDC and will come back unchanged.',
    memberCard: 'Each member’s “Kerberos” card is in their profile.',
  },
  kinds: {
    user: 'Member',
    service: 'Service',
    run: 'Run',
  },
  principals: {
    title: 'Principals',
    help: 'Members (created at their first “graal kinit”), the services you declare and the runs of your projects, in the realm {{realm}}.',
    columns: {
      principal: 'Principal',
      kind: 'Kind',
      owner: 'Bound to',
      kvno: 'kvno',
    },
    search: 'Search a principal',
    keytab: 'Keytab',
    keytabLabel: 'Download the keytab of {{name}}',
    revokeLabel: 'Revoke {{name}}',
    restoreLabel: 'Restore {{name}}',
    rotate: 'New key',
    rotateLabel: 'New key for {{name}}',
    removeLabel: 'Remove {{name}}',
    remove: 'Remove',
    revoke: 'Revoke',
    restore: 'Restore',
    revokedBadge: 'Revoked',
    removed: '{{name}} removed.',
    restored: '{{name}} restored: the KDC is restarting progressively, the member gets a certificate again.',
    revoked: '{{name}} revoked: no certificate is issued any more.',
    rotated: '{{name}}: new key (kvno {{kvno}}). Download the new keytab.',
    removeTitle: 'Remove {{name}}?',
    removeConfirm:
      'Its keytabs stop working once the KDC has restarted. The service that uses them no longer authenticates.',
    revokeTitle: 'Revoke {{name}}?',
    revokeConfirm:
      'The member leaves the KDC and no longer gets a certificate; the name stays theirs, never given to anyone else. A ticket already issued stays valid until its end (8 hours at most).',
    revokedNote:
      'A revoked member stays listed, marked “Revoked”: “Restore” puts them back in the KDC under the same name (500 members at most). A member deleted from the identity provider is revoked by graal every day.',
    subject: 'SSO identifier (sub) of the member',
    declared: 'Declared by an administrator',
    empty: {
      title: 'No principal',
      description: 'Declare a service below; runs and members arrive by themselves.',
    },
  },
  service: {
    title: 'Declare a service principal',
    help: 'To kerberise one of your services against this KDC (Hive metastore, NameNode, HTTP with SPNEGO): its keytab can then be downloaded, in the realm {{realm}}.',
    name: 'Name',
    nameHelp: '<service>/<host>, without realm. “HTTP” is the only upper-case service.',
    problems: {
      format:
        'The form <service>/<host>: lower-case service (or HTTP), host in lower case, digits, “.” and “-”.',
      reserved: 'Reserved name: krbtgt, kadmin, kiprop, K/M and run/ cannot be declared.',
    },
    refusedField: 'Name refused by the server.',
    created: '{{name}} declared: the KDC is restarting progressively.',
    submit: 'Declare',
  },
  card: {
    title: 'Your Kerberos ticket',
    realm: 'Realm',
    principal: 'Your principal',
    kdc: 'KDC',
    reachCluster:
      'The KDC can only be reached from your organisation’s cluster: the HTTPS relay that will open it to workstations is coming. Outside the cluster, “graal kinit” fails and says why.',
    reachProxy:
      'The KDC is reached through the HTTPS relay of graal: a workstation outside the cluster gets its ticket.',
    principalHelp:
      'Derived from your user name and frozen to your account at your first “graal kinit”: renaming yourself no longer changes it.',
    commandsTitle: 'From your workstation',
    commandsHelp:
      'You need the graal CLI (Node 24 or later) and MIT Kerberos with PKINIT (packages krb5-pkinit and krb5-k5tls on Debian and Ubuntu, the second for the HTTPS relay). You sign in through your SSO, the ticket lasts 8 hours at most; the private key is created on the workstation and never leaves it.',
    commandsLabel: 'Commands',
    caTitle: 'PKINIT authority',
    caHelp:
      'The public anchor of your realm: “graal kinit” stores it itself; download it only for workstation tools that need it.',
    krb5Title: 'krb5.conf',
    krb5Help:
      'Rendered by graal: AES only, TCP only, no DNS. Replace {{marker}} by the absolute path of the authority; “graal kinit” does it for you.',
    download: 'Download {{file}}',
    states: {
      noKdc: {
        title: 'No Kerberos KDC',
        description: 'Your organisation has no managed KDC: its administrator can create one.',
      },
      ssoOff: {
        title: 'Tickets through SSO turned off',
        description:
          'Your organisation has a managed KDC, but has not turned on member tickets through SSO. Its administrator can turn them on.',
      },
      notHuman: {
        title: 'For members of the organisation',
        description:
          'A Kerberos ticket through SSO is issued to a member of this organisation signed in with their SSO, never to a platform administrator nor to an agent token.',
      },
      nameInvalid: {
        title: 'Unusable user name',
        description:
          'No principal can be derived from your user name (lower case, digits, “.”, “_”, “-”, no space). Your organisation’s administrator can fix it.',
      },
      unavailable: {
        title: 'Managed Kerberos not available',
        description: 'This graal installation has no managed KDC.',
      },
    },
  },
};
