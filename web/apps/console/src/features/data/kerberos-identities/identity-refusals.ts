// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import type { FieldErrors } from '@/components/patterns';
import { dynamicT, k2Failure } from '@/features/admin/kerberos/k2-errors';

/**
 * The EXPLICIT refusals of writing a Kerberos identity (ADR 0114, lots K2 and K3), read in the server's FIXED
 * text (`KerberosIdentityManager`, `KerberosClusterSecrets`) and translated UNDER THEIR FIELD: the contract's
 * `Error` schema has no field level. Order = priority (most precise first); an unknown refusal keeps the text of
 * `k2Failure`. Adding a line means translating it in fr AND in en (`kerberosK2.identities.form.refusals.<key>`).
 */
export const IDENTITY_REFUSALS = [
  // The designated Secret (lot K3): shape, then the names graal creates.
  {
    status: 400,
    contains: 'secret_name names a Secret that graal creates',
    field: 'secretName',
    key: 'secretNameReserved',
  },
  {
    status: 400,
    contains: 'secret_name must be the name of a Kubernetes Secret',
    field: 'secretName',
    key: 'secretName',
  },
  { status: 400, contains: 'secret_name is required', field: 'secretName', key: 'secretNameRequired' },
  { status: 400, contains: 'secret_key must be the key', field: 'secretKey', key: 'secretKey' },
  { status: 400, contains: 'secret_key is required', field: 'secretKey', key: 'secretKeyRequired' },
  { status: 400, contains: 'content must be keytab or delegation-token', field: 'content', key: 'content' },
  { status: 400, contains: 'kvno must be', field: 'kvno', key: 'kvno' },
  // The Secret's location (`KerberosClusterSecrets#placementProblem`): the runs namespace and a shared namespace
  // are only visible to the server.
  {
    status: 400,
    contains: 'is the run namespace of the platform',
    field: 'infrastructure',
    key: 'runNamespace',
  },
  {
    status: 400,
    contains: "is the platform's or a system namespace",
    field: 'infrastructure',
    key: 'systemNamespace',
  },
  // Security review of #954 (minor 2): (cluster, namespace); an infrastructure of ANOTHER tenant is not counted.
  {
    status: 400,
    contains: 'is not exclusive to it on its cluster',
    field: 'infrastructure',
    key: 'sharedNamespace',
  },
  { status: 400, contains: 'other infrastructure(s)', field: 'infrastructure', key: 'sharedNamespace' },
  { status: 400, contains: 'has no namespace of its own', field: 'infrastructure', key: 'noNamespace' },
  { status: 400, contains: 'is shared between tenants', field: 'infrastructure', key: 'shared' },
  { status: 400, contains: 'is not a Kubernetes cluster', field: 'infrastructure', key: 'notKubernetes' },
  {
    status: 400,
    contains: 'infrastructure_id is not an infrastructure',
    field: 'infrastructure',
    key: 'infrastructureUnknown',
  },
  {
    status: 400,
    contains: 'infrastructure_id is required',
    field: 'infrastructure',
    key: 'infrastructureRequired',
  },
  // The permission on the infrastructure (lot K3): 403 that names it.
  { status: 403, contains: '/infrastructure/edit', field: 'infrastructure', key: 'infrastructureForbidden' },
  // Realm and principal.
  {
    status: 400,
    contains: 'realm_id designates the realm of the managed KDC',
    field: 'realm',
    key: 'realmManaged',
  },
  { status: 400, contains: 'realm_id is not a realm of the tenant', field: 'realm', key: 'realmUnknown' },
  {
    status: 400,
    contains: 'principal must be in the realm of realm_id',
    field: 'principal',
    key: 'principalRealm',
  },
  { status: 400, contains: 'takes no secret_id', field: 'name', key: 'noSecretId' },
] as const satisfies readonly { status: number; contains: string; field: string; key: string }[];

export type IdentityRefusal = (typeof IDENTITY_REFUSALS)[number];

/** The refusal recognized in this error (`message`, `reason`, `hint` of the body), if there is one. */
export function identityRefusal(error: unknown): IdentityRefusal | undefined {
  if (!(error instanceof ApiError)) return undefined;
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as Record<
    string,
    unknown
  >;
  const texts = [body['message'], body['reason'], body['hint']].filter(
    (value): value is string => typeof value === 'string',
  );
  return IDENTITY_REFUSALS.find(
    (refusal: IdentityRefusal) =>
      refusal.status === error.status && texts.some((text) => text.includes(refusal.contains)),
  );
}

/** For `ResourceForm`: the explicit refusal UNDER its field and in the banner; otherwise the text of `k2Failure`. */
export const identityServerError =
  (t: TFunction) =>
  (error: ApiError): { fields?: FieldErrors; message: string } => {
    const refusal = identityRefusal(error);
    if (!refusal) return { message: k2Failure(t, error) };
    const message = dynamicT(t)(`kerberosK2.identities.form.refusals.${refusal.key}`);
    return { fields: { [refusal.field]: message }, message };
  };
