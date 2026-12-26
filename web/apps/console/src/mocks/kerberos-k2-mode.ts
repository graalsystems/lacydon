// SPDX-License-Identifier: Apache-2.0
/**
 * The scenario of the mock's Kerberos realms and identities (ADR 0114, lot K2), read by
 * `kerberos-k2-handlers.ts`, and by `access-db.ts` / `l07-db.ts` for their `demo` seeds (labeled secrets,
 * kerberized connections) — without cross imports between these modules.
 *
 * `sessionStorage['graal.mock.kerberos-k2']`:
 *   absent — served, nothing declared (the other smoke tests see no change);
 *   `demo` — two realms, three identities of `prj_conso`, their secrets, an HDFS connection that points to an
 *            identity and a Hive metastore in the OLD mode (to be converted);
 *   `off` — the backend from before PR 2: 501 `kerberos.realms` / `kerberos.identities` everywhere;
 *   `identities-forbidden` — `demo`, but identities answer 403 (member without permission on the project).
 */
export type K2Mode = 'served' | 'demo' | 'off' | 'identities-forbidden';

export function k2Mode(): K2Mode {
  const value =
    typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.kerberos-k2');
  return value === 'demo' || value === 'off' || value === 'identities-forbidden' ? value : 'served';
}

/** The `demo` seeds (secrets, connections): set for `identities-forbidden` too. */
export const k2Seeded = () => k2Mode() === 'demo' || k2Mode() === 'identities-forbidden';

const DAY = 86_400_000;
/** A date relative to the REAL clock: "expires soon" and "expired" stay true whatever the day. */
export const fromNow = (days: number) => new Date(Date.now() + days * DAY).toISOString();

/** The secrets of the `demo` identities (no real value: `dummy-value-…`). */
export type K2DemoSecret = {
  id: string;
  name: string;
  description: string;
  data: string;
  created: string;
  updated: string;
  labels: Record<string, string>;
};

export function k2DemoSecrets(at: (offsetMs: number) => string): K2DemoSecret[] {
  const project = 'prj_conso';
  return [
    {
      id: 'krb-svc-graal-keytab',
      name: 'KRB_SVC_GRAAL_KEYTAB',
      description: 'Keytab of the svc-graal service account (Active Directory).',
      data: 'dummy-value-keytab-svc-graal',
      created: at(-9 * DAY),
      updated: at(-9 * DAY),
      labels: {
        'graal.systems/project': project,
        'graal.systems/kerberos-keytab': 'true',
        'graal.systems/kerberos-realm': 'AD.ENERGIE.FR',
      },
    },
    {
      id: 'krb-svc-batch-password',
      name: 'KRB_SVC_BATCH_PASSWORD',
      description: 'Password of the svc-batch service account (Active Directory).',
      data: 'dummy-value-mdp-svc-batch',
      created: at(-40 * DAY),
      updated: at(-40 * DAY),
      labels: {
        'graal.systems/project': project,
        'graal.systems/kerberos-password': 'true',
        'graal.systems/kerberos-realm': 'AD.ENERGIE.FR',
      },
    },
    {
      id: 'krb-lac-keytab',
      name: 'KRB_LAC_INGEST_KEYTAB',
      description: 'Keytab of the ingestion principal of the historical lake (MIT KDC).',
      data: 'dummy-value-keytab-lac',
      created: at(-60 * DAY),
      updated: at(-60 * DAY),
      labels: {
        'graal.systems/project': project,
        'graal.systems/kerberos-keytab': 'true',
        'graal.systems/kerberos-realm': 'LAC.INTERNAL',
      },
    },
    {
      // The OLD mode: the metastore keytab, bound to its destination (`lowcode-host`), to be converted.
      id: 'krb-hive-keytab',
      name: 'KRB_HIVE_KEYTAB',
      description: 'Keytab of the svc-hive account, set on the hive-ad connection (old mode).',
      data: btoa('dummy-value-keytab-hive'),
      created: at(-20 * DAY),
      updated: at(-20 * DAY),
      labels: {
        'graal.systems/project': project,
        'lowcode-host': 'hms.ad.energie.fr:9083',
        'graal.systems/kerberos-keytab': 'true',
      },
    },
  ];
}
