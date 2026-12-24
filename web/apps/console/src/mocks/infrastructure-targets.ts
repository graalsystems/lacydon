// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';
import { notPlatformAdmin } from './billing-db';
import type { ContractInfrastructure } from './db';

/**
 * Rules of the Kubernetes target of an infrastructure, in mock (contract 89a4417c,
 * `InfrastructureManager#checkTargetWrite` and `POST /infrastructures/{id}/check`).
 *
 * Replayable identically: a namespace ending in `-read` simulates a kubeconfig without the
 * required permissions (400 `KUBECONFIG_INSUFFICIENT_RIGHTS`), a kubeconfig without `server:` an unreachable
 * apiserver (400 `KUBECONFIG_UNREACHABLE`). The kubeconfig is never kept or returned.
 */
const ERROR = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: ERROR });

const NAMESPACE = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/u;
const MODES = ['in-cluster', 'kubeconfig', 'frompod'];
const str = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** The permissions of the reference `graal-scheduler` Role, as the apiserver judges them. */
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

/** The explicit refusal of a target, or `undefined` if it can be written. */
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
  if (namespace.endsWith('-read')) return badRequest('KUBECONFIG_INSUFFICIENT_RIGHTS', MISSING(namespace));
  return undefined;
}

/** What the server keeps AND returns of the target: never the kubeconfig. */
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
 * Creation: a TENANT admin who sets a kubeconfig, a namespace or a context makes the target
 * untrusted (`TargetChange.of(null, after)` does not count the mode). Otherwise trusted.
 */
export function trustedAtCreation(target: Record<string, unknown> | undefined): boolean {
  return !(
    target &&
    notPlatformAdmin() &&
    (str(target['mode']) === 'kubeconfig' || str(target['namespace']) !== '' || str(target['context']) !== '')
  );
}

/** Modification of the target: true if the platform writes it, false if it is a tenant admin. */
export const trustedAfterTargetWrite = (): boolean => !notPlatformAdmin();

/**
 * 400 `KUBECONFIG_REQUIRED`: a tenant admin who changes alone the namespace or context of a
 * target whose credentials come from the platform (trusted, kubeconfig mode) must send their
 * own kubeconfig in the same request.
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

/** `InfrastructureCheck`: ready, except `graal-run-gpu` (ServiceAccount absent, logs refused). */
export function infrastructureCheck(infrastructure: ContractInfrastructure) {
  const incomplete = infrastructure.id === 'inf_graal_run_gpu';
  const kubeconfig = infrastructure.target?.mode === 'kubeconfig';
  return {
    namespace: infrastructure.target?.namespace ?? 'graal-run',
    server: kubeconfig ? 'https://api.cluster-client.example.com:6443' : 'https://10.43.0.1:443',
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
