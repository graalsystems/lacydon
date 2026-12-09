// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldErrors, FieldSpec, FormValues } from '@/components/patterns';
import {
  COUNTRY,
  descriptionField,
  edited,
  optionalText,
  RESOURCE_NAME,
  text,
  withText,
} from '../shared/form-helpers';
import {
  CONNECTION_MODES,
  instanceTypeSummary,
  type ContractInfrastructureTarget,
  type ContractInstanceTypeFull,
  type ContractRightCheck,
  type InfrastructureInput,
  type InfrastructureTargetInput,
} from './infrastructure-api';

/**
 * Formulaire d'une infrastructure (lot L5), création et définition. Pur, testé par
 * `infrastructure-forms.test.ts`.
 *
 * Les types d'instance autorisés se cochent un par un (un interrupteur par type du catalogue,
 * champ `allow__<id>`) : un sélecteur multiple n'existe pas dans les patterns, et une liste libre
 * laisserait saisir un type inconnu.
 *
 * Connexion (2026-10-24) : « cluster de la plateforme » (`in-cluster`, l'identité de graal-api) ou
 * « kubeconfig » (texte ou fichier importé, contexte facultatif) ; dans les deux cas un namespace
 * facultatif (vide = namespace d'exécution de la plateforme). Le kubeconfig n'est JAMAIS pré-rempli :
 * le serveur ne le rend pas. À l'édition, le laisser vide garde celui qui est enregistré — aucune
 * opération sur `/target/kubeconfig` n'est alors émise.
 */
const ALLOW = 'allow__';
export const allowField = (id: string) => `${ALLOW}${id}`;

/** Label DNS-1123, comme `KubernetesTarget.namespace` au contrat (≤ 63, vide autorisé). */
export const NAMESPACE = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/u;
export const NAMESPACE_MAX = 63;
/** Au-delà, ce n'est plus un kubeconfig (même ordre de grandeur que l'import de fichier). */
export const KUBECONFIG_MAX = 1024 * 1024;
const CONTEXT_MAX = 253;

export function allowedFrom(values: FormValues, catalog: readonly ContractInstanceTypeFull[]): string[] {
  return catalog.map((type) => type.id ?? '').filter((id) => id !== '' && values[allowField(id)] === true);
}

/** Le mode de connexion d'une cible ; une infrastructure sans cible est `in-cluster` (graine du chart). */
export const modeOf = (target: ContractInfrastructureTarget | undefined): string =>
  target?.mode && target.mode !== '' ? target.mode : 'in-cluster';

export type InfrastructureFormOptions = {
  /** Mode de la cible enregistrée (édition) : un `frompod` reste proposé pour ne pas être perdu. */
  currentMode?: string;
  /** Un kubeconfig est déjà enregistré : le champ vide le garde (édition en mode kubeconfig). */
  storedKubeconfig?: boolean;
};

const modesFor = (options: InfrastructureFormOptions): string[] =>
  options.currentMode && !(CONNECTION_MODES as readonly string[]).includes(options.currentMode)
    ? [...CONNECTION_MODES, options.currentMode]
    : [...CONNECTION_MODES];

export function infrastructureSchema(
  t: TFunction,
  catalog: readonly ContractInstanceTypeFull[],
  options: InfrastructureFormOptions = {},
) {
  const modes = modesFor(options);
  return z
    .object({
      name: z
        .custom<string>((value) => text(value) !== '', 'required')
        .refine((value) => RESOURCE_NAME.test(text(value)), t('admin.common.errors.resourceName')),
      description: optionalText(),
      location: optionalText(64),
      country: z
        .unknown()
        .optional()
        .refine((value) => text(value) === '' || COUNTRY.test(text(value)), t('admin.common.errors.country')),
      mode: z.custom<string>((value) => typeof value === 'string' && modes.includes(value), 'required'),
      namespace: z
        .unknown()
        .optional()
        .refine(
          (value) =>
            text(value) === '' || (text(value).length <= NAMESPACE_MAX && NAMESPACE.test(text(value))),
          t('admin.infrastructures.errors.namespace'),
        ),
      context: optionalText(CONTEXT_MAX),
      kubeconfig: z
        .unknown()
        .optional()
        .refine((value) => typeof value !== 'string' || value.length <= KUBECONFIG_MAX, 'tooLong'),
    })
    .passthrough()
    .superRefine((values, context) => {
      // Un kubeconfig est exigé en mode kubeconfig, sauf s'il y en a déjà un d'enregistré.
      if (values.mode === 'kubeconfig' && !options.storedKubeconfig && text(values.kubeconfig) === '')
        context.addIssue({ code: 'custom', path: ['kubeconfig'], message: 'required' });
      // Au moins un type d'instance : sans lui, aucun run ne peut être planifié sur la cible.
      if (catalog.length > 0 && allowedFrom(values as FormValues, catalog).length === 0)
        context.addIssue({
          code: 'custom',
          path: [allowField(catalog[0]?.id ?? '')],
          message: t('admin.infrastructures.errors.noInstanceType'),
        });
    });
}

export function infrastructureDefaults(catalog: readonly ContractInstanceTypeFull[]): FormValues {
  return {
    name: '',
    description: '',
    location: '',
    country: 'FR',
    mode: 'in-cluster',
    namespace: '',
    kubeconfig: '',
    context: '',
    ...Object.fromEntries(catalog.map((type) => [allowField(type.id ?? ''), (type.gpus ?? 0) === 0])),
  };
}

export function infrastructureValuesOf(
  entry: {
    name?: string;
    description?: string;
    location?: string;
    country?: string;
    allowed_instance_types?: string[];
    target?: ContractInfrastructureTarget;
  },
  catalog: readonly ContractInstanceTypeFull[],
): FormValues {
  return {
    name: entry.name ?? '',
    description: entry.description ?? '',
    location: entry.location ?? '',
    country: entry.country ?? '',
    mode: modeOf(entry.target),
    namespace: entry.target?.namespace ?? '',
    // Jamais pré-rempli : le serveur ne rend pas le kubeconfig, et la console ne le garde pas.
    kubeconfig: '',
    context: entry.target?.context ?? '',
    ...Object.fromEntries(
      catalog.map((type) => [
        allowField(type.id ?? ''),
        (entry.allowed_instance_types ?? []).includes(type.id ?? ''),
      ]),
    ),
  };
}

const isKubeconfig = (values: Record<string, unknown>) => values['mode'] === 'kubeconfig';

export function infrastructureFields(
  t: TFunction,
  catalog: readonly ContractInstanceTypeFull[],
  options: InfrastructureFormOptions & { mode?: 'create' | 'edit' } = {},
): FieldSpec[] {
  const keep = options.mode === 'edit' && options.storedKubeconfig;
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.infrastructures.fields.name'),
      description: t('admin.common.resourceNameHelp'),
      required: true,
      placeholder: 'graal-run-gpu',
    },
    {
      name: 'location',
      kind: 'text',
      label: t('admin.infrastructures.fields.location'),
      placeholder: 'fr-par',
    },
    {
      name: 'country',
      kind: 'text',
      label: t('admin.infrastructures.fields.country'),
      description: t('admin.common.countryHelp'),
      placeholder: 'FR',
    },
    descriptionField(t('admin.infrastructures.fields.description')),
    {
      name: 'mode',
      kind: 'select',
      label: t('admin.infrastructures.fields.mode'),
      required: true,
      options: modesFor(options).map((mode) => ({
        value: mode,
        label:
          mode === 'in-cluster'
            ? t('admin.infrastructures.modes.inCluster')
            : mode === 'kubeconfig'
              ? t('admin.infrastructures.modes.kubeconfig')
              : mode,
      })),
    },
    {
      name: 'namespace',
      kind: 'text',
      label: t('admin.infrastructures.fields.namespace'),
      description: t('admin.infrastructures.namespaceHelp'),
      placeholder: t('admin.infrastructures.namespacePlaceholder'),
    },
    {
      name: 'kubeconfig',
      kind: 'textfile',
      label: t('admin.infrastructures.fields.kubeconfig'),
      description: keep
        ? t('admin.infrastructures.kubeconfigKeep')
        : t('admin.infrastructures.kubeconfigHelp'),
      required: !keep,
      accept: '.yaml,.yml,.kubeconfig,.conf,text/yaml,application/yaml',
      placeholder: keep
        ? t('admin.infrastructures.kubeconfigKeepPlaceholder')
        : 'apiVersion: v1\nkind: Config\n…',
      visibleWhen: isKubeconfig,
    },
    {
      name: 'context',
      kind: 'text',
      label: t('admin.infrastructures.fields.context'),
      description: t('admin.infrastructures.contextHelp'),
      visibleWhen: isKubeconfig,
    },
    ...catalog
      .filter((type): type is ContractInstanceTypeFull & { id: string } => Boolean(type.id))
      .map((type): FieldSpec => ({
        name: allowField(type.id),
        kind: 'switch',
        label: type.id,
        description: instanceTypeSummary(type),
      })),
  ];
}

/** Le kubeconfig tel que saisi (le YAML est sensible aux espaces) ; vide s'il n'y a que des blancs. */
const kubeconfigOf = (values: FormValues): string => {
  const raw = values['kubeconfig'];
  return typeof raw === 'string' && raw.trim() !== '' ? raw : '';
};

/** La cible décrite par le formulaire, sans clé vide. */
export function targetFrom(values: FormValues): InfrastructureTargetInput {
  const mode = text(values['mode']) || 'in-cluster';
  const namespace = text(values['namespace']);
  const target: InfrastructureTargetInput = { type: 'kubernetes', mode };
  if (namespace) target.namespace = namespace;
  if (mode === 'kubeconfig') {
    const kubeconfig = kubeconfigOf(values);
    const context = text(values['context']);
    if (kubeconfig) target.kubeconfig = kubeconfig;
    if (context) target.context = context;
  }
  return target;
}

export function toInfrastructurePayload(
  values: FormValues,
  catalog: readonly ContractInstanceTypeFull[],
): InfrastructureInput {
  return {
    name: text(values['name']),
    type: 'kubernetes',
    ...withText(values, 'description'),
    ...withText(values, 'location'),
    ...withText(values, 'country'),
    allowed_instance_types: allowedFrom(values, catalog),
    target: targetFrom(values),
  };
}

/**
 * Définition : l'objet complet ; seuls les champs édités changent. La cible n'est réécrite que si
 * le mode, le namespace ou le contexte change, ou si un NOUVEAU kubeconfig est saisi — un formulaire
 * réenvoyé tel quel n'émet aucune opération sur `/target`, et un kubeconfig laissé vide n'émet
 * jamais `/target/kubeconfig`.
 */
export function toInfrastructureEditPayload(
  entry: Record<string, unknown>,
  values: FormValues,
  catalog: readonly ContractInstanceTypeFull[],
) {
  const next: Record<string, unknown> = {
    ...edited(entry, values, ['name', 'description', 'location', 'country']),
    allowed_instance_types: allowedFrom(values, catalog),
  };
  const before = (entry['target'] ?? undefined) as ContractInfrastructureTarget | undefined;
  const wanted = targetFrom(values);
  const unchanged =
    wanted.kubeconfig === undefined &&
    modeOf(before) === wanted.mode &&
    (before?.namespace ?? '') === (wanted.namespace ?? '') &&
    (wanted.mode !== 'kubeconfig' || (before?.context ?? '') === (wanted.context ?? ''));
  if (unchanged) return next;
  const target: Record<string, unknown> = {
    ...before,
    type: before?.type ?? 'kubernetes',
    mode: wanted.mode,
  };
  for (const key of ['namespace', 'context'] as const) {
    if (wanted[key]) target[key] = wanted[key];
    else delete target[key];
  }
  if (wanted.kubeconfig) target['kubeconfig'] = wanted.kubeconfig;
  next['target'] = target;
  return next;
}

/** `pods/log` · `roles.rbac.authorization.k8s.io` · `serviceaccounts graal-run` : ce que l'apiserver a jugé. */
export const rightLabel = (check: ContractRightCheck): string =>
  `${check.resource ?? ''}${check.group ? `.${check.group}` : ''}${check.name ? ` ${check.name}` : ''}`;

// --- erreurs nommées du serveur -------------------------------------------------------------

/** Codes d'erreur de la vérification et de l'écriture d'une cible (contrat 89a4417c). */
export const INFRASTRUCTURE_ERROR_CODES = [
  'KUBECONFIG_INSUFFICIENT_RIGHTS',
  'KUBECONFIG_UNREACHABLE',
  'KUBECONFIG_PLATFORM_ADMIN_ONLY',
  'KUBECONFIG_TENANT_ADMIN_ONLY',
  'KUBECONFIG_SERVER_NOT_ALLOWED',
  'KUBECONFIG_REQUIRED',
  'INVALID_KUBECONFIG',
  'INFRASTRUCTURE_NAMESPACE_INVALID',
  'INFRASTRUCTURE_CONFIGURATION_ERROR',
] as const;
export type InfrastructureErrorCode = (typeof INFRASTRUCTURE_ERROR_CODES)[number];

const CODE_IN_TEXT = new RegExp(`\\b(${INFRASTRUCTURE_ERROR_CODES.join('|')})\\b`, 'u');

function bodyTexts(error: ApiError): string[] {
  const body = error.body;
  if (typeof body !== 'object' || body === null) return [];
  return ['message', 'reason', 'error', 'hint']
    .map((key) => (body as Record<string, unknown>)[key])
    .filter((value): value is string => typeof value === 'string' && value.trim() !== '');
}

/**
 * Le code nommé d'une erreur : `code` du corps, sinon le préfixe d'un 403 levé par
 * `ResponseStatusException` (« KUBECONFIG_PLATFORM_ADMIN_ONLY: … », sans `code` dans le corps).
 */
export function infrastructureErrorCode(error: ApiError): InfrastructureErrorCode | undefined {
  const known = INFRASTRUCTURE_ERROR_CODES.find((code) => code === error.code);
  if (known) return known;
  for (const value of bodyTexts(error)) {
    const found = CODE_IN_TEXT.exec(value)?.[1];
    if (found) return found as InfrastructureErrorCode;
  }
  return undefined;
}

/**
 * Le namespace et les droits manquants d'un 400 `KUBECONFIG_INSUFFICIENT_RIGHTS`, lus dans le
 * message (« The kubeconfig lacks rights in namespace NS: create pods, get serviceaccounts graal-run
 * (absent) (POST /infrastructures/{id}/check lists every right) »). `undefined` si illisible.
 */
export function missingRightsOf(message: string): { namespace: string; rights: string[] } | undefined {
  const match = /lacks rights in namespace (\S+): ([\s\S]*)$/u.exec(message);
  if (!match) return undefined;
  let list = match[2] ?? '';
  const tail = list.lastIndexOf(' (POST /infrastructures');
  if (tail >= 0) list = list.slice(0, tail);
  const rights = list
    .split(', ')
    .map((right) => right.trim())
    .filter((right) => right !== '');
  return { namespace: match[1] ?? '', rights };
}

/** L'apiserver et la cause d'un 400 `KUBECONFIG_UNREACHABLE` (« The Kubernetes API server S cannot… : C »). */
function unreachableOf(message: string): { server: string; cause: string } | undefined {
  const match = /API server (.+?) cannot be used with this kubeconfig: ([\s\S]*)$/u.exec(message);
  return match ? { server: match[1] ?? '', cause: (match[2] ?? '').trim() } : undefined;
}

/**
 * Raison FIXE d'un `KUBECONFIG_UNREACHABLE` (contrat, revue sécurité) : `unreachable`, `tls`,
 * `http_<code>`, `server_not_allowed`, `invalid_kubeconfig` — jamais un message d'exception. Une
 * raison inconnue (serveur antérieur) s'affiche telle quelle.
 */
export function unreachableCause(t: TFunction, cause: string): string {
  const http = /^http_(\d{3})$/u.exec(cause);
  if (http) return t('admin.infrastructures.unreachableReasons.http', { code: http[1] ?? '' });
  switch (cause) {
    case 'unreachable':
      return t('admin.infrastructures.unreachableReasons.unreachable');
    case 'tls':
      return t('admin.infrastructures.unreachableReasons.tls');
    case 'server_not_allowed':
      return t('admin.infrastructures.unreachableReasons.serverNotAllowed');
    case 'invalid_kubeconfig':
      return t('admin.infrastructures.unreachableReasons.invalidKubeconfig');
    default:
      return cause;
  }
}

/**
 * Message traduit d'une erreur nommée (création, définition, vérification) ; `undefined` pour une
 * erreur inconnue (le pattern garde alors son texte générique). Jamais de kubeconfig dans le texte :
 * le serveur n'en met aucun dans ses messages, et la console n'y ajoute que l'apiserver et le namespace.
 */
export function infrastructureErrorMessage(t: TFunction, error: ApiError): string | undefined {
  const code = infrastructureErrorCode(error);
  if (!code) return undefined;
  const texts = bodyTexts(error);
  switch (code) {
    case 'KUBECONFIG_INSUFFICIENT_RIGHTS': {
      const parsed = texts.map(missingRightsOf).find(Boolean);
      return parsed && parsed.rights.length > 0
        ? t('admin.infrastructures.serverErrors.insufficientRights', {
            namespace: parsed.namespace,
            rights: parsed.rights.join(' · '),
          })
        : t('admin.infrastructures.serverErrors.insufficientRightsUnknown');
    }
    case 'KUBECONFIG_UNREACHABLE': {
      const parsed = texts.map(unreachableOf).find(Boolean);
      if (!parsed) return t('admin.infrastructures.serverErrors.unreachableUnknown');
      const cause = unreachableCause(t, parsed.cause);
      // « of the kubeconfig » : le client n'a pas pu être construit, aucun apiserver n'a répondu.
      return parsed.server === 'of the kubeconfig'
        ? t('admin.infrastructures.serverErrors.unreachableNoServer', { cause })
        : t('admin.infrastructures.serverErrors.unreachable', { server: parsed.server, cause });
    }
    case 'KUBECONFIG_PLATFORM_ADMIN_ONLY':
      return t('admin.infrastructures.serverErrors.platformAdminOnly');
    case 'KUBECONFIG_TENANT_ADMIN_ONLY':
      return t('admin.infrastructures.serverErrors.tenantAdminOnly');
    case 'KUBECONFIG_SERVER_NOT_ALLOWED':
      return t('admin.infrastructures.serverErrors.serverNotAllowed');
    case 'KUBECONFIG_REQUIRED':
      return t('admin.infrastructures.serverErrors.kubeconfigRequired');
    case 'INVALID_KUBECONFIG':
      return t('admin.infrastructures.serverErrors.invalidKubeconfig');
    case 'INFRASTRUCTURE_NAMESPACE_INVALID':
      return t('admin.infrastructures.errors.namespace');
    case 'INFRASTRUCTURE_CONFIGURATION_ERROR':
      return t('admin.infrastructures.serverErrors.notKubernetes');
  }
}

/** `mapServerError` du formulaire : le bandeau traduit, et le champ fautif quand il est connu. */
export function infrastructureServerError(
  t: TFunction,
  error: ApiError,
): { fields?: FieldErrors; message?: string } {
  const message = infrastructureErrorMessage(t, error);
  const code = infrastructureErrorCode(error);
  const fields: FieldErrors = {};
  if (code === 'INFRASTRUCTURE_NAMESPACE_INVALID')
    fields['namespace'] = t('admin.infrastructures.errors.namespace');
  if (code === 'INVALID_KUBECONFIG')
    fields['kubeconfig'] = t('admin.infrastructures.serverErrors.invalidKubeconfig');
  if (code === 'KUBECONFIG_REQUIRED')
    fields['kubeconfig'] = t('admin.infrastructures.serverErrors.kubeconfigRequired');
  return { ...(Object.keys(fields).length > 0 ? { fields } : {}), ...(message ? { message } : {}) };
}
