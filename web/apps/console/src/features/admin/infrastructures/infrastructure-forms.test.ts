// SPDX-License-Identifier: Apache-2.0
import { ApiError, toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  allowedFrom,
  allowField,
  infrastructureDefaults,
  infrastructureErrorCode,
  infrastructureErrorMessage,
  infrastructureFields,
  infrastructureSchema,
  infrastructureServerError,
  infrastructureValuesOf,
  missingRightsOf,
  toInfrastructureEditPayload,
  toInfrastructurePayload,
} from './infrastructure-forms';

const CATALOG = [
  { id: 'Standard_Development_D2_v1', cpus: 2, memory: '4Gi', gpus: 0 },
  { id: 'Standard_GPU_N8_v1', cpus: 8, memory: '64Gi', gpus: 1, gpu_memory: '24Gi' },
];

describe('infrastructure', () => {
  const schema = infrastructureSchema(t, CATALOG);

  it('un interrupteur par type d’instance ; les types sans GPU sont cochés par défaut', () => {
    const defaults = infrastructureDefaults(CATALOG);
    expect(defaults[allowField('Standard_Development_D2_v1')]).toBe(true);
    expect(defaults[allowField('Standard_GPU_N8_v1')]).toBe(false);
    const switches = infrastructureFields(t, CATALOG).filter((field) => field.kind === 'switch');
    // Tailles par le formateur partagé (`Intl` : espaces insécables, ramenés à l'espace pour comparer).
    expect(switches.map((field) => [field.label, field.description?.replace(/\s/gu, ' ')])).toEqual([
      ['Standard_Development_D2_v1', '2 vCPU · 4 Go'],
      ['Standard_GPU_N8_v1', '8 vCPU · 64 Go · 1 GPU · 24 Go'],
    ]);
    // Le kubeconfig n'apparaît qu'en mode kubeconfig, en champ « texte ou fichier ».
    const kubeconfig = infrastructureFields(t, CATALOG).find((field) => field.name === 'kubeconfig');
    expect(kubeconfig?.kind).toBe('textfile');
    expect(kubeconfig?.accept).toContain('.kubeconfig');
    expect(kubeconfig?.visibleWhen?.({ mode: 'in-cluster' })).toBe(false);
    expect(kubeconfig?.visibleWhen?.({ mode: 'kubeconfig' })).toBe(true);
  });

  it('nom k8s, pays ISO, et au moins un type d’instance', () => {
    const valid = { ...infrastructureDefaults(CATALOG), name: 'graal-run-batch' };
    expect(schema.safeParse(valid).success).toBe(true);
    expect(
      issues(
        schema.safeParse({
          ...valid,
          name: 'Graal Run',
          country: 'France',
          [allowField('Standard_Development_D2_v1')]: false,
        }),
      ),
    ).toEqual({
      name: 'admin.common.errors.resourceName',
      country: 'admin.common.errors.country',
      [allowField('Standard_Development_D2_v1')]: 'admin.infrastructures.errors.noInstanceType',
    });
  });

  it('corps : cible `kubernetes` en mode `in-cluster`, types cochés seulement', () => {
    expect(
      toInfrastructurePayload(
        {
          ...infrastructureDefaults(CATALOG),
          name: ' graal-run-batch ',
          location: 'fr-par',
          description: '',
        },
        CATALOG,
      ),
    ).toEqual({
      name: 'graal-run-batch',
      type: 'kubernetes',
      location: 'fr-par',
      country: 'FR',
      allowed_instance_types: ['Standard_Development_D2_v1'],
      target: { type: 'kubernetes', mode: 'in-cluster' },
    });
  });

  it('définition : la cible n’est jamais touchée ; ajouter un type remplace la liste, rien d’autre', () => {
    const entry = {
      id: 'inf_1',
      name: 'graal-run',
      type: 'kubernetes',
      country: 'FR',
      target: { type: 'kubernetes', mode: 'in-cluster' },
      allowed_instance_types: ['Standard_Development_D2_v1'],
    };
    const values = infrastructureValuesOf(entry, CATALOG);
    expect(allowedFrom(values, CATALOG)).toEqual(['Standard_Development_D2_v1']);
    const patch = toJsonPatch(
      entry,
      toInfrastructureEditPayload(entry, { ...values, [allowField('Standard_GPU_N8_v1')]: true }, CATALOG),
    );
    // `toJsonPatch` remplace un tableau en entier (pas d'opérations par indice).
    expect(patch).toEqual([
      {
        op: 'replace',
        path: '/allowed_instance_types',
        value: ['Standard_Development_D2_v1', 'Standard_GPU_N8_v1'],
      },
    ]);
    expect(patch.some((operation) => operation.path.startsWith('/target'))).toBe(false);
  });
});

const KUBECONFIG = [
  'apiVersion: v1',
  'kind: Config',
  'clusters:',
  '- name: client',
  '  cluster:',
  '    server: https://api.cluster-client.exemple.fr:6443',
].join('\n');

describe('infrastructure — connexion par kubeconfig et namespace', () => {
  const create = infrastructureSchema(t, CATALOG);
  const valid = { ...infrastructureDefaults(CATALOG), name: 'cluster-client' };

  it('namespace : label DNS-1123 de 63 caractères au plus, vide accepté', () => {
    expect(create.safeParse({ ...valid, namespace: '' }).success).toBe(true);
    expect(create.safeParse({ ...valid, namespace: 'graal-runs-2' }).success).toBe(true);
    for (const namespace of ['Graal', '-graal', 'graal-', 'graal_run', 'a'.repeat(64)])
      expect(issues(create.safeParse({ ...valid, namespace }))).toEqual({
        namespace: 'admin.infrastructures.errors.namespace',
      });
  });

  it('mode kubeconfig : kubeconfig exigé à la création, pas à l’édition quand il est enregistré', () => {
    expect(issues(create.safeParse({ ...valid, mode: 'kubeconfig', kubeconfig: '  ' }))).toEqual({
      kubeconfig: 'required',
    });
    const edit = infrastructureSchema(t, CATALOG, { currentMode: 'kubeconfig', storedKubeconfig: true });
    expect(edit.safeParse({ ...valid, mode: 'kubeconfig', kubeconfig: '' }).success).toBe(true);
    expect(issues(create.safeParse({ ...valid, mode: 'frompod' }))).toEqual({ mode: 'required' });
  });

  it('corps : kubeconfig tel quel, contexte et namespace ; rien de vide', () => {
    expect(
      toInfrastructurePayload(
        { ...valid, mode: 'kubeconfig', kubeconfig: KUBECONFIG, context: ' prod ', namespace: 'graal-runs' },
        CATALOG,
      ).target,
    ).toEqual({
      type: 'kubernetes',
      mode: 'kubeconfig',
      kubeconfig: KUBECONFIG,
      context: 'prod',
      namespace: 'graal-runs',
    });
    // En in-cluster, un kubeconfig resté dans le formulaire ne part JAMAIS.
    expect(
      toInfrastructurePayload({ ...valid, kubeconfig: KUBECONFIG, context: 'prod', namespace: '' }, CATALOG)
        .target,
    ).toEqual({ type: 'kubernetes', mode: 'in-cluster' });
  });

  it('édition : kubeconfig jamais pré-rempli ; vide = aucune opération sur /target/kubeconfig', () => {
    const entry = {
      id: 'inf_2',
      name: 'cluster-client',
      type: 'kubernetes',
      target: { type: 'kubernetes', mode: 'kubeconfig', namespace: 'graal-runs', context: 'prod' },
      allowed_instance_types: ['Standard_Development_D2_v1'],
    };
    const values = infrastructureValuesOf(entry, CATALOG);
    expect(values).toMatchObject({
      mode: 'kubeconfig',
      namespace: 'graal-runs',
      context: 'prod',
      kubeconfig: '',
    });
    const patch = (next: Record<string, unknown>) =>
      toJsonPatch(entry, toInfrastructureEditPayload(entry, { ...values, ...next }, CATALOG));
    expect(patch({})).toEqual([]);
    expect(patch({ namespace: 'graal-batch' })).toEqual([
      { op: 'replace', path: '/target/namespace', value: 'graal-batch' },
    ]);
    expect(patch({ kubeconfig: KUBECONFIG })).toEqual([
      { op: 'add', path: '/target/kubeconfig', value: KUBECONFIG },
    ]);
    // Retour au cluster de la plateforme : le contexte tombe, le namespace vidé aussi.
    expect(patch({ mode: 'in-cluster', namespace: '' })).toEqual([
      { op: 'replace', path: '/target/mode', value: 'in-cluster' },
      { op: 'remove', path: '/target/namespace' },
      { op: 'remove', path: '/target/context' },
    ]);
    // Un mode inconnu de la console (`frompod`) reste proposé, pour ne pas être perdu.
    const fields = infrastructureFields(t, CATALOG, { currentMode: 'frompod', mode: 'edit' });
    expect(fields.find((field) => field.name === 'mode')?.options?.map((option) => option.value)).toEqual([
      'in-cluster',
      'kubeconfig',
      'frompod',
    ]);
  });

  it('édition d’une graine sans cible : aucune opération /target tant que rien ne change', () => {
    const entry = { id: 'inf_graal_run', name: 'graal-run', type: 'kubernetes', allowed_instance_types: [] };
    const values = infrastructureValuesOf(entry, CATALOG);
    expect(
      toJsonPatch(entry, toInfrastructureEditPayload(entry, values, CATALOG)).filter((operation) =>
        operation.path.startsWith('/target'),
      ),
    ).toEqual([]);
    expect(
      toJsonPatch(
        entry,
        toInfrastructureEditPayload(entry, { ...values, namespace: 'graal-batch' }, CATALOG),
      ),
    ).toContainEqual({
      op: 'add',
      path: '/target',
      value: { type: 'kubernetes', mode: 'in-cluster', namespace: 'graal-batch' },
    });
  });
});

describe('infrastructure — erreurs nommées du serveur', () => {
  const insufficient = new ApiError(400, {
    code: 'KUBECONFIG_INSUFFICIENT_RIGHTS',
    message:
      'The kubeconfig lacks rights in namespace graal-runs: create pods, get serviceaccounts graal-run (absent) (POST /infrastructures/{id}/check lists every right)',
  });

  it('droits insuffisants : namespace et liste des droits manquants, lus dans le message', () => {
    expect(missingRightsOf(String((insufficient.body as { message: string }).message))).toEqual({
      namespace: 'graal-runs',
      rights: ['create pods', 'get serviceaccounts graal-run (absent)'],
    });
    expect(infrastructureServerError(t, insufficient)).toEqual({
      message:
        'admin.infrastructures.serverErrors.insufficientRights:graal-runs,create pods · get serviceaccounts graal-run (absent)',
    });
  });

  it('403 sans code dans le corps : le préfixe du message suffit', () => {
    const forbidden = new ApiError(403, {
      status: 403,
      error: 'Forbidden',
      message:
        'KUBECONFIG_PLATFORM_ADMIN_ONLY: only the platform administrator can change the Kubernetes target',
    });
    expect(infrastructureErrorCode(forbidden)).toBe('KUBECONFIG_PLATFORM_ADMIN_ONLY');
    expect(infrastructureErrorMessage(t, forbidden)).toBe(
      'admin.infrastructures.serverErrors.platformAdminOnly',
    );
  });

  it('apiserver injoignable, namespace refusé, erreur inconnue', () => {
    const unreachable = new ApiError(400, {
      code: 'KUBECONFIG_UNREACHABLE',
      message:
        'The Kubernetes API server https://10.0.0.1:6443 cannot be used with this kubeconfig: Unauthorized',
    });
    expect(infrastructureErrorMessage(t, unreachable)).toBe(
      'admin.infrastructures.serverErrors.unreachable:https://10.0.0.1:6443,Unauthorized',
    );
    // Raisons FIXES du serveur (revue sécurité) : traduites ; client non construit : sans apiserver.
    const fixed = (server: string, cause: string) =>
      infrastructureErrorMessage(
        t,
        new ApiError(400, {
          code: 'KUBECONFIG_UNREACHABLE',
          message: `The Kubernetes API server ${server} cannot be used with this kubeconfig: ${cause}`,
        }),
      );
    expect(fixed('https://10.0.0.1:6443', 'tls')).toBe(
      'admin.infrastructures.serverErrors.unreachable:https://10.0.0.1:6443,admin.infrastructures.unreachableReasons.tls',
    );
    expect(fixed('https://10.0.0.1:6443', 'http_401')).toBe(
      'admin.infrastructures.serverErrors.unreachable:https://10.0.0.1:6443,admin.infrastructures.unreachableReasons.http:401',
    );
    expect(fixed('of the kubeconfig', 'invalid_kubeconfig')).toBe(
      'admin.infrastructures.serverErrors.unreachableNoServer:admin.infrastructures.unreachableReasons.invalidKubeconfig',
    );
    expect(
      infrastructureServerError(
        t,
        new ApiError(400, { code: 'INFRASTRUCTURE_NAMESPACE_INVALID', message: 'x' }),
      ),
    ).toEqual({
      fields: { namespace: 'admin.infrastructures.errors.namespace' },
      message: 'admin.infrastructures.errors.namespace',
    });
    expect(
      infrastructureServerError(
        t,
        new ApiError(400, {
          code: 'KUBECONFIG_REQUIRED',
          message:
            'Changing the namespace of infrastructure inf_1, whose credentials were set by the platform, requires your own kubeconfig in the same request',
        }),
      ),
    ).toEqual({
      fields: { kubeconfig: 'admin.infrastructures.serverErrors.kubeconfigRequired' },
      message: 'admin.infrastructures.serverErrors.kubeconfigRequired',
    });
    expect(infrastructureServerError(t, new ApiError(400, { code: 'MISSING_PARAMETER' }))).toEqual({});
  });
});
