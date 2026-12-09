// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import { descriptionField, oneOf, optionalText, text, withText } from '../shared/form-helpers';
import { FIREWALL_TYPES, type FirewallRuleInput, type FirewallType } from './firewall-api';

/**
 * Formulaires du pare-feu (lot L5) : règle (création, définition) et vérification d'une adresse.
 * Purs, testés par `firewall-forms.test.ts`.
 *
 * Une règle ENTRANTE autorise une SOURCE externe (adresse ou bloc CIDR) à joindre une cible de la
 * plateforme ; une règle SORTANTE autorise une cible de la plateforme à joindre une DESTINATION
 * externe. Le côté externe est toujours une adresse IPv4 ou un bloc CIDR (c'est ce que
 * `FirewallRuleHandler#matches` sait comparer) ; le côté plateforme est un nom.
 */
export const FIREWALL_PROTOCOLS = ['tcp', 'udp', 'any'] as const;

/** Cibles nommées de la plateforme (côté interne d'une règle). */
export const PLATFORM_TARGETS = ['console', 'api', 'mcp', 'graal-run'] as const;

const OCTET = '(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)';
export const IPV4 = new RegExp(`^${OCTET}(\\.${OCTET}){3}$`, 'u');
export const CIDR = new RegExp(`^${OCTET}(\\.${OCTET}){3}/(3[0-2]|[12]?\\d)$`, 'u');
export const isAddress = (value: string) => IPV4.test(value) || CIDR.test(value);

/** `443`, `80,443`, `8000-8080`, `*` — ports valides de 1 à 65535, plage croissante. */
export function isPortSpec(value: string): boolean {
  if (value === '*') return true;
  return value.split(',').every((part) => {
    const [start = '', end] = part.trim().split('-');
    const port = (raw: string) => /^\d{1,5}$/u.test(raw) && Number(raw) >= 1 && Number(raw) <= 65535;
    if (end === undefined) return port(start);
    return port(start) && port(end) && Number(start) < Number(end);
  });
}

/**
 * Le formulaire manipule le côté EXTERNE (`address`, une adresse ou un bloc CIDR) et le côté
 * PLATEFORME (`platform`, un nom) ; `toFirewallRulePayload` les range en `source` / `target` selon
 * le sens. Changer de sens garde donc des valeurs cohérentes, jamais une adresse dans une liste.
 */
export function firewallRuleSchema(t: TFunction) {
  return z.object({
    type: oneOf(FIREWALL_TYPES),
    protocol: oneOf(FIREWALL_PROTOCOLS),
    ports: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => isPortSpec(text(value)), t('admin.firewall.errors.ports')),
    address: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => isAddress(text(value)), t('admin.firewall.errors.address')),
    platform: oneOf(PLATFORM_TARGETS),
    description: optionalText(),
  });
}

export const firewallDefaults = (): FormValues => ({
  type: 'ingress',
  protocol: 'tcp',
  ports: '443',
  address: '',
  platform: 'console',
  description: '',
});

/** Valeurs d'une règle existante (édition) : le côté externe est la source d'une entrante. */
export function firewallValuesOf(rule: {
  type?: string;
  protocol?: string;
  ports?: string;
  source?: string;
  target?: string;
  description?: string;
}): FormValues {
  const egress = rule.type === 'egress';
  return {
    type: egress ? 'egress' : 'ingress',
    protocol: rule.protocol ?? 'tcp',
    ports: rule.ports ?? '',
    address: (egress ? rule.target : rule.source) ?? '',
    platform: (egress ? rule.source : rule.target) ?? '',
    description: rule.description ?? '',
  };
}

export function firewallRuleFields(t: TFunction): FieldSpec[] {
  const isEgress = (values: Record<string, unknown>) => values['type'] === 'egress';
  const platform = PLATFORM_TARGETS.map((target) => ({
    value: target,
    label: t(`admin.firewall.targets.${target}`),
  }));
  return [
    {
      name: 'type',
      kind: 'select',
      label: t('admin.firewall.fields.type'),
      required: true,
      options: FIREWALL_TYPES.map((type) => ({ value: type, label: t(`admin.firewall.types.${type}`) })),
    },
    {
      name: 'protocol',
      kind: 'select',
      label: t('admin.firewall.fields.protocol'),
      required: true,
      options: FIREWALL_PROTOCOLS.map((protocol) => ({
        value: protocol,
        label: t(`admin.firewall.protocols.${protocol}`),
      })),
    },
    {
      name: 'ports',
      kind: 'text',
      label: t('admin.firewall.fields.ports'),
      description: t('admin.firewall.fields.portsHelp'),
      required: true,
      placeholder: '443',
    },
    // Même valeur, libellé selon le sens : source externe d'une entrante, destination d'une sortante.
    {
      name: 'address',
      kind: 'text',
      label: t('admin.firewall.fields.source'),
      description: t('admin.firewall.fields.sourceHelp'),
      required: true,
      placeholder: '203.0.113.0/24',
      visibleWhen: (values) => !isEgress(values),
    },
    {
      name: 'address',
      kind: 'text',
      label: t('admin.firewall.fields.egressTarget'),
      description: t('admin.firewall.fields.egressTargetHelp'),
      required: true,
      placeholder: '198.51.100.0/24',
      visibleWhen: isEgress,
    },
    {
      name: 'platform',
      kind: 'select',
      label: t('admin.firewall.fields.target'),
      required: true,
      options: platform,
      visibleWhen: (values) => !isEgress(values),
    },
    {
      name: 'platform',
      kind: 'select',
      label: t('admin.firewall.fields.egressSource'),
      required: true,
      options: platform,
      visibleWhen: isEgress,
    },
    descriptionField(t('admin.firewall.fields.description')),
  ];
}

export function toFirewallRulePayload(values: FormValues): FirewallRuleInput {
  const type: FirewallType = FIREWALL_TYPES.find((candidate) => candidate === values['type']) ?? 'ingress';
  const address = text(values['address']);
  const platform = text(values['platform']);
  return {
    type,
    protocol: text(values['protocol']) || 'tcp',
    ports: text(values['ports']),
    source: type === 'egress' ? platform : address,
    target: type === 'egress' ? address : platform,
    ...withText(values, 'description'),
  };
}

/** Objet complet édité : `toJsonPatch` n'émet que les champs changés. Une description vidée est retirée. */
export function toFirewallRuleEditPayload(entry: Record<string, unknown>, values: FormValues) {
  const next: Record<string, unknown> = { ...entry, ...toFirewallRulePayload(values) };
  if (!text(values['description'])) delete next['description'];
  return next;
}

// --- vérifier une adresse ---------------------------------------------------------------

export function ipCheckSchema(t: TFunction) {
  return z.object({
    ip: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => IPV4.test(text(value)), t('admin.firewall.errors.ip')),
  });
}

export const ipCheckFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'ip',
    kind: 'text',
    label: t('admin.firewall.check.ip'),
    description: t('admin.firewall.check.ipHelp'),
    required: true,
    placeholder: '81.250.12.40',
  },
];
