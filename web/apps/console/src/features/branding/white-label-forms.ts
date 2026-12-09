// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import {
  BRAND_NAME_MAX,
  isCustomDomain,
  isHexColor,
  isLogoUrl,
  isUploadedLogoPath,
  LOGIN_THEMES,
  type ContractStyle,
} from './style-api';

/**
 * Formulaire « Marque blanche » (F9.11) : cinq clés de `Style.metadata`, éditées en JSON Patch.
 * Pur, testé par `white-label.test.ts`. Mêmes règles que `TenantManager#problem` AVANT le réseau ;
 * le serveur reste juge (400 `STYLE_INVALID`, placé sur le champ qu'il nomme).
 */
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** Champ du formulaire → clé de `metadata`. */
export const WHITE_LABEL_KEYS = {
  brandName: 'brand_name',
  logoUrl: 'logo_url',
  primaryColor: 'primary_color',
  loginTheme: 'login_theme',
  customDomain: 'custom_domain',
} as const;
type WhiteLabelField = keyof typeof WHITE_LABEL_KEYS;

export const whiteLabelSchema = z.object({
  brandName: z.custom<string>((value) => text(value).length <= BRAND_NAME_MAX, 'tooLong'),
  logoUrl: z.custom<string>(
    (value) => text(value) === '' || isLogoUrl(text(value)) || isUploadedLogoPath(text(value)),
    'invalid',
  ),
  primaryColor: z.custom<string>((value) => text(value) === '' || isHexColor(text(value)), 'invalid'),
  loginTheme: z.custom<string>(
    (value) => text(value) === '' || LOGIN_THEMES.some((theme) => theme === value),
    'invalid',
  ),
  customDomain: z.custom<string>((value) => text(value) === '' || isCustomDomain(text(value)), 'invalid'),
});

export function whiteLabelValues(style: ContractStyle | undefined): FormValues {
  const metadata = style?.metadata ?? {};
  const values: FormValues = {};
  for (const [field, key] of Object.entries(WHITE_LABEL_KEYS)) {
    const value = metadata[key];
    values[field] = typeof value === 'string' ? value : '';
  }
  return values;
}

export function whiteLabelFields(t: TFunction): FieldSpec[] {
  const field = (name: WhiteLabelField) => ({
    name,
    label: t(`branding.fields.${name}`),
    description: t(`branding.fields.${name}Help`),
  });
  return [
    { ...field('brandName'), kind: 'text', placeholder: t('branding.fields.brandNamePlaceholder') },
    { ...field('logoUrl'), kind: 'text', placeholder: 'https://', wide: true },
    { ...field('primaryColor'), kind: 'text', placeholder: '#RRGGBB' },
    {
      ...field('loginTheme'),
      kind: 'select',
      options: LOGIN_THEMES.map((theme) => ({ value: theme, label: t(`branding.loginThemes.${theme}`) })),
    },
    { ...field('customDomain'), kind: 'text', placeholder: 'console.example.com' },
  ];
}

/**
 * L'objet COMPLET édité (`toJsonPatch` le compare à l'original) : les autres clés de `metadata`
 * restent, un champ vidé retire sa clé — jamais `''`, que le backend lirait comme une valeur.
 */
export function toWhiteLabelPayload(style: ContractStyle, values: FormValues): ContractStyle {
  const metadata: Record<string, unknown> = { ...(style.metadata ?? {}) };
  for (const [field, key] of Object.entries(WHITE_LABEL_KEYS)) {
    const raw = text(values[field]);
    const value = field === 'customDomain' ? raw.toLowerCase() : raw;
    if (value) metadata[key] = value;
    else delete metadata[key];
  }
  const next: ContractStyle = { ...style };
  if (Object.keys(metadata).length > 0) next.metadata = metadata;
  else delete next.metadata;
  return next;
}

/** `400 STYLE_INVALID` : « Style invalid: logo_url must be an https URL… » → le champ `logoUrl`. */
export function whiteLabelFieldOf(message: string): WhiteLabelField | undefined {
  return (Object.entries(WHITE_LABEL_KEYS) as [WhiteLabelField, string][]).find(([, key]) =>
    message.includes(key),
  )?.[0];
}
