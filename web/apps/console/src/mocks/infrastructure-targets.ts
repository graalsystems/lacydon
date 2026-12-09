// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';
import { notPlatformAdmin } from './billing-db';
import type { ContractInfrastructure } from './db';

/**
 * Règles de la cible Kubernetes d'une infrastructure, en mock (contrat 89a4417c,
 * `InfrastructureManager#checkTargetWrite` et `POST /infrastructures/{id}/check`).
 *
 * Rejouable à l'identique : un namespace qui finit par `-lecture` simule un kubeconfig sans les
 * droits requis (400 `KUBECONFIG_INSUFFICIENT_RIGHTS`), un kubeconfig sans `server:` un apiserver
 * injoignable (400 `KUBECONFIG_UNREACHABLE`). Le kubeconfig n'est jamais gardé ni rendu.
 */
const ERROR = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: ERROR });

const NAMESPACE = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/u;
const MODES = ['in-cluster', 'kubeconfig', 'frompod'];
const str = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** Les droits du Role `graal-scheduler` de référence, tels que l'apiserver les juge. */
const RIGHTS = [
  { verb: 'create', resource: 'pods', group: '', required: true },
  { verb: 'get', resource: 'pods', group: '', required: true },
  { verb: 'list', resource: 'pods', group: '', required: true },
  { verb: 'watch', resource: 'pods', group: '', required: true },
  { verb: 'delete', resource: 'pods', group: '', required: true },
  { verb: 'get', resource: 'pods/log', group: '', required: true },
  { verb: 'create', resource: 'configmaps', group: '', required: true },
  { verb: 'create', resource: 'secrets', group: '', required: true },
  { verb: 'create', resource: 'services', group: '', required: true },
  { verb: 'get', resource: 'serviceaccounts', group: '', required: true, name: 'graal-run' },
  { verb: 'create', resource: 'deployments', group: 'apps', required: false },
  { verb: 'get', resource: 'resourcequotas', group: '', required: false },
] as const;

const MISSING = (namespace: string) =>
  `The kubeconfig lacks rights in namespace ${namespace}: create pods, get pods/log, get serviceaccounts graal-run (absent) (POST /infrastructures/{id}/check lists every right)`;

/** Le refus nommé d'une cible, ou `undefined` si elle s'écrit. */
export function infrastructureTargetRefusal(
  target: Record<string, unknown>,
  options: { storedKubeconfig?: boolean } = {},
) {
  const mode = str(target['mode']) || 'in-cluster';
  if (!MODES.includes(mode)) return badRequest('INVALID_PARAMETER', `Unknown mode ${mode}`);
  const namespace = str(target['namespace']);
  if (namespace && (namespace.length > 63 || !NAMESPACE.test(namespace)))
    return badRequest(
      'INFRASTRUCTURE_NAMESPACE_INVALID',
      `Namespace '${namespace.slice(0, 80)}' is invalid: a Kubernetes namespace is a DNS-1123 label`,
    );
  if (mode === 'kubeconfig') {
    const kubeconfig = typeof target['kubeconfig'] === 'string' ? target['kubeconfig'] : '';
    if (!kubeconfig.trim() && !options.storedKubeconfig)
      return badRequest('INVALID_KUBECONFIG', 'Kubeconfig refused: missing');
    if (kubeconfig.trim() && !/^\s*server:\s*\S+/mu.test(kubeconfig) && !kubeconfig.startsWith('base64:'))
      return badRequest(
        'KUBECONFIG_UNREACHABLE',
        'The Kubernetes API server of the kubeconfig cannot be used with this kubeconfig: no cluster server',
      );
  } else if (target['kubeconfig'] !== undefined) {
    return badRequest('INVALID_PARAMETER', `A kubeconfig is only read in mode kubeconfig, not ${mode}`);
  }
  if (namespace.endsWith('-lecture')) return badRequest('KUBECONFIG_INSUFFICIENT_RIGHTS', MISSING(namespace));
  return undefined;
}

/** Ce que le serveur garde ET rend de la cible : jamais le kubeconfig. */
export function storedTarget(target: Record<string, unknown>): NonNullable<ContractInfrastructure['target']> {
  const namespace = str(target['namespace']);
  const context = str(target['context']);
  const mode = str(target['mode']) || 'in-cluster';
  return {
    type: str(target['type']) || 'kubernetes',
    mode,
    ...(namespace ? { namespace } : {}),
    ...(context && mode === 'kubeconfig' ? { context } : {}),
  };
}

/**
 * Création : un admin de LOCATAIRE qui pose un kubeconfig, un namespace ou un contexte rend la cible
 * non fiable (`TargetChange.of(null, after)` ne compte pas le mode). Sinon fiable.
 */
export function trustedAtCreation(target: Record<string, unknown> | undefined): boolean {
  return !(
    target &&
    notPlatformAdmin() &&
    (str(target['mode']) === 'kubeconfig' || str(target['namespace']) !== '' || str(target['context']) !== '')
  );
}

/** Modification de la cible : vraie si la plateforme l'écrit, fausse si c'est un admin de locataire. */
export const trustedAfterTargetWrite = (): boolean => !notPlatformAdmin();

/**
 * 400 `KUBECONFIG_REQUIRED` : un admin de locataire qui change seul le namespace ou le contexte d'une
 * cible dont les identifiants viennent de la plateforme (fiable, mode kubeconfig) doit envoyer son
 * propre kubeconfig dans la même requête.
 */
export function kubeconfigRequired(
  before: ContractInfrastructure,
  operations: { op: string; path: string }[],
): ReturnType<typeof badRequest> | undefined {
  if (!notPlatformAdmin() || before.trusted === false || before.target?.mode !== 'kubeconfig')
    return undefined;
  const sends = (path: string) => operations.some((operation) => operation.path === path);
  if (sends('/target/kubeconfig')) return undefined;
  const field = sends('/target/namespace') ? 'namespace' : sends('/target/context') ? 'context' : undefined;
  return field
    ? badRequest(
        'KUBECONFIG_REQUIRED',
        `Changing the ${field} of infrastructure ${before.id}, whose credentials were set by the platform, requires your own kubeconfig in the same request`,
      )
    : undefined;
}

/** `InfrastructureCheck` : prêt, sauf `graal-run-gpu` (ServiceAccount absent, logs refusés). */
export function infrastructureCheck(infrastructure: ContractInfrastructure) {
  const incomplete = infrastructure.id === 'inf_graal_run_gpu';
  const kubeconfig = infrastructure.target?.mode === 'kubeconfig';
  return {
    namespace: infrastructure.target?.namespace ?? 'graal-run',
    server: kubeconfig ? 'https://api.cluster-client.exemple.fr:6443' : 'https://10.43.0.1:443',
    checks: RIGHTS.map((right) => {
      const refused =
        incomplete &&
        (right.resource === 'pods/log' ||
          right.resource === 'serviceaccounts' ||
          right.resource === 'deployments');
      return {
        ...right,
        allowed: !refused,
        ...(refused
          ? { reason: right.resource === 'serviceaccounts' ? 'absent' : 'RBAC: no rule allows this verb' }
          : {}),
      };
    }),
    ready: !incomplete,
  };
}
