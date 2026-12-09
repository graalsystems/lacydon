// SPDX-License-Identifier: Apache-2.0
/**
 * Le scénario des realms et identités Kerberos du mock (ADR 0114, lot K2), lu par `kerberos-k2-handlers.ts`, et par
 * `access-db.ts` / `l07-db.ts` pour leurs graines `demo` (secrets étiquetés, connexions kerbérisées) — sans import
 * croisé entre ces modules.
 *
 * `sessionStorage['graal.mock.kerberos-k2']` :
 *   absent — servis, rien de déclaré (les autres smokes ne voient aucun changement) ;
 *   `demo` — deux realms, trois identités de `prj_conso`, leurs secrets, une connexion HDFS qui désigne une identité
 *            et un métastore Hive en ANCIEN mode (à convertir) ;
 *   `off` — le backend d'avant la PR 2 : 501 `kerberos.realms` / `kerberos.identities` partout ;
 *   `identities-forbidden` — `demo`, mais les identités répondent 403 (membre sans droit sur le projet).
 */
export type K2Mode = 'served' | 'demo' | 'off' | 'identities-forbidden';

export function k2Mode(): K2Mode {
  const value =
    typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.kerberos-k2');
  return value === 'demo' || value === 'off' || value === 'identities-forbidden' ? value : 'served';
}

/** Les graines `demo` (secrets, connexions) : posées aussi pour `identities-forbidden`. */
export const k2Seeded = () => k2Mode() === 'demo' || k2Mode() === 'identities-forbidden';

const DAY = 86_400_000;
/** Une date relative à l'horloge RÉELLE : « expire bientôt » et « expirée » restent vrais quel que soit le jour. */
export const fromNow = (days: number) => new Date(Date.now() + days * DAY).toISOString();

/** Les secrets des identités `demo` (aucune valeur réelle : `valeur-factice-…`). */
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
      description: 'Keytab du compte de service svc-graal (Active Directory).',
      data: 'valeur-factice-keytab-svc-graal',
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
      description: 'Mot de passe du compte de service svc-batch (Active Directory).',
      data: 'valeur-factice-mdp-svc-batch',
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
      description: 'Keytab du principal d’ingestion du lac historique (KDC MIT).',
      data: 'valeur-factice-keytab-lac',
      created: at(-60 * DAY),
      updated: at(-60 * DAY),
      labels: {
        'graal.systems/project': project,
        'graal.systems/kerberos-keytab': 'true',
        'graal.systems/kerberos-realm': 'LAC.INTERNAL',
      },
    },
    {
      // L'ANCIEN mode : la keytab du métastore, liée à sa destination (`lowcode-host`), à convertir.
      id: 'krb-hive-keytab',
      name: 'KRB_HIVE_KEYTAB',
      description: 'Keytab du compte svc-hive, posée sur la connexion hive-ad (ancien mode).',
      data: 'valeur-factice-keytab-hive',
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
