// SPDX-License-Identifier: Apache-2.0
import type { FormValues } from '@/components/patterns';
import { REALM_ENCTYPES, type KerberosRealm, type KerberosRealmInput, type RealmEnctype } from './realm-api';

/**
 * Pure logic of the "Realms" tab (ADR 0114, lot K2), tested by `realm-model.test.ts`. The rules are those
 * of the contract (`KerberosRealm`) and of the plan: the server remains the judge, the console refuses
 * before the round trip what
 * will not pass.
 */

/** `Krb5Conf.REALM`, in capitals (the contract: "DNS labels in upper case"). */
export const REALM_NAME = /^[A-Z0-9](?:[A-Z0-9._-]{0,252}[A-Z0-9])?$/u;
/** `host` or `host:port`, like the KDCs of a connection (`DataConnections`). */
const HOST_PORT = /^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,252})(?::(\d{1,5}))?$/u;
/** A host, or a DNS suffix `.example.com` (`[domain_realm]`). */
const DOMAIN = /^\.?[A-Za-z0-9](?:[A-Za-z0-9-]{0,62})(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}))*$/u;
export const MAX_KDCS = 5;
/** Floor of the durations: 5 min (AD floor of 120 s + margin). */
export const MIN_LIFETIME = 300;

/** The name of an "encryption" field of the form (one switch per enctype of the contract). */
export const enctypeField = (enctype: RealmEnctype) => `enctype_${REALM_ENCTYPES.indexOf(enctype)}`;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const lines = (value: unknown): string[] =>
  Array.isArray(value) ? [...new Set(value.map(text).filter((entry) => entry !== ''))] : [];
type CapathRow = { target?: string; via?: string };
const rows = (value: unknown): CapathRow[] =>
  Array.isArray(value)
    ? value.filter((row): row is CapathRow => typeof row === 'object' && row !== null)
    : [];
const lifetime = (value: unknown): number | undefined =>
  typeof value === 'number' && Number.isFinite(value) ? value : undefined;

/** A name refused before sending: format, reserved to the platform, realm of the managed KDC, already declared. */
export type RealmNameProblem = 'nameFormat' | 'nameReserved' | 'nameManaged' | 'nameTaken';

export function realmNameProblem(
  name: string,
  context: { managedRealm?: string | undefined; declared?: readonly string[] } = {},
): RealmNameProblem | undefined {
  if (!REALM_NAME.test(name)) return 'nameFormat';
  if (name === 'GRAAL' || name.endsWith('.GRAAL')) return 'nameReserved';
  if (context.managedRealm && name === context.managedRealm) return 'nameManaged';
  if ((context.declared ?? []).includes(name)) return 'nameTaken';
  return undefined;
}

export const isKdcAddress = (value: string): boolean => {
  const match = HOST_PORT.exec(value);
  if (!match) return false;
  const port = match[1];
  return port === undefined || (Number(port) >= 1 && Number(port) <= 65_535);
};
export const isDomainEntry = (value: string): boolean => DOMAIN.test(value);

export type RealmIssue = { path: string; key: string; params?: Record<string, string | number> };

/** The refusals of the form, each under ITS field (`kerberosK2.realms.form.problems.<key>`). */
export function realmIssues(
  values: FormValues,
  context: { mode: 'create' | 'edit'; managedRealm?: string | undefined; declared?: readonly string[] },
): RealmIssue[] {
  const issues: RealmIssue[] = [];
  if (context.mode === 'create') {
    const name = text(values['name']);
    if (name === '') issues.push({ path: 'name', key: 'required' });
    else {
      const problem = realmNameProblem(name, context);
      if (problem) issues.push({ path: 'name', key: problem });
    }
  }
  const kdcs = lines(values['kdcs']);
  if (kdcs.length === 0) issues.push({ path: 'kdcs', key: 'required' });
  else if (kdcs.length > MAX_KDCS) issues.push({ path: 'kdcs', key: 'kdcsMax' });
  else {
    const wrong = kdcs.find((kdc) => !isKdcAddress(kdc));
    if (wrong) issues.push({ path: 'kdcs', key: 'kdc', params: { value: wrong } });
  }
  const wrongDomain = lines(values['domainRealm']).find((entry) => !isDomainEntry(entry));
  if (wrongDomain) issues.push({ path: 'domainRealm', key: 'domain', params: { value: wrongDomain } });
  const seen = new Set<string>();
  rows(values['capaths']).forEach((row, index) => {
    const target = text(row.target);
    const via = text(row.via);
    if (target === '' && via === '') return;
    if (!REALM_NAME.test(target))
      issues.push({ path: 'capaths', key: 'capathTarget', params: { row: index + 1 } });
    else if (via !== '.' && !REALM_NAME.test(via))
      issues.push({ path: 'capaths', key: 'capathVia', params: { row: index + 1 } });
    else if (seen.has(target))
      issues.push({ path: 'capaths', key: 'capathDuplicate', params: { row: index + 1 } });
    seen.add(target);
  });
  for (const field of ['ticketLifetime', 'renewLifetime']) {
    const value = values[field];
    if (value === undefined || value === null || value === '') continue;
    const seconds = lifetime(value);
    if (seconds === undefined || !Number.isInteger(seconds) || seconds < MIN_LIFETIME)
      issues.push({ path: field, key: 'lifetime' });
  }
  return issues;
}

/** The values of the form: empty on creation, those of the realm read on editing. */
export function realmValues(realm?: KerberosRealm): FormValues {
  const enctypes = realm?.enctypes ?? [];
  return {
    name: realm?.name ?? '',
    kdcs: realm?.kdcs?.length ? [...realm.kdcs] : [''],
    ...Object.fromEntries(
      REALM_ENCTYPES.map((enctype) => [enctypeField(enctype), enctypes.includes(enctype)]),
    ),
    domainRealm: [...(realm?.domain_realm ?? [])],
    capaths: Object.entries(realm?.capaths ?? {}).map(([target, via]) => ({ target, via })),
    ticketLifetime: realm?.ticket_lifetime,
    renewLifetime: realm?.renew_lifetime,
    description: realm?.description ?? '',
  };
}

/** The modifiable fields, in the shape of the contract; an empty field is not emitted (the server default). */
function realmFields(values: FormValues): Omit<KerberosRealmInput, 'name'> {
  const out: Omit<KerberosRealmInput, 'name'> = { kdcs: lines(values['kdcs']) };
  const enctypes = REALM_ENCTYPES.filter((enctype) => values[enctypeField(enctype)] === true);
  if (enctypes.length > 0) out.enctypes = enctypes;
  const domains = lines(values['domainRealm']);
  if (domains.length > 0) out.domain_realm = domains;
  const capaths = Object.fromEntries(
    rows(values['capaths'])
      .map((row) => [text(row.target), text(row.via)] as const)
      .filter(([target, via]) => target !== '' && via !== ''),
  );
  if (Object.keys(capaths).length > 0) out.capaths = capaths;
  const ticket = lifetime(values['ticketLifetime']);
  if (ticket !== undefined) out.ticket_lifetime = ticket;
  const renew = lifetime(values['renewLifetime']);
  if (renew !== undefined) out.renew_lifetime = renew;
  const description = text(values['description']);
  if (description !== '') out.description = description;
  return out;
}

export const toRealmInput = (values: FormValues): KerberosRealmInput => ({
  name: text(values['name']),
  ...realmFields(values),
});

const EDITABLE = [
  'kdcs',
  'enctypes',
  'domain_realm',
  'capaths',
  'ticket_lifetime',
  'renew_lifetime',
  'description',
] as const;

/**
 * Editing: the COMPLETE object (`toJsonPatch` compares with the original) — modifiable fields replaced, an
 * emptied field
 * removed, the name (immutable) and the server fields kept.
 */
export function toRealmEdit(realm: KerberosRealm, values: FormValues): KerberosRealm {
  const next: Record<string, unknown> = { ...realm };
  for (const key of EDITABLE) delete next[key];
  return { ...next, ...realmFields(values) } as KerberosRealm;
}

/** A readable duration: `36000` → `10 h`, `5400` → `1 h 30 min`, `300` → `5 min`, `45` → `45 s`. */
export function formatLifetime(seconds: number | undefined): string | undefined {
  if (seconds === undefined) return undefined;
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  const rest = seconds % 60;
  const parts = [hours ? `${hours} h` : '', minutes ? `${minutes} min` : '', rest ? `${rest} s` : ''].filter(
    Boolean,
  );
  return parts.length > 0 ? parts.join(' ') : '0 s';
}

/** Declared realms first (by name), the realm of the managed KDC at the end. */
export const realmSortValue = (realm: KerberosRealm) => `${realm.managed ? 1 : 0}:${realm.name ?? ''}`;

/** The realm of the managed KDC, if it is projected in the list. */
export const managedRealmOf = (realms: readonly KerberosRealm[] | undefined) =>
  (realms ?? []).find((realm) => realm.managed === true);
