// SPDX-License-Identifier: Apache-2.0
// ESLint 9 — flat config unique pour tout web/ (chaque paquet lance `eslint .`).
import js from '@eslint/js';
import jsxA11y from 'eslint-plugin-jsx-a11y';
import reactHooks from 'eslint-plugin-react-hooks';
import reactRefresh from 'eslint-plugin-react-refresh';
import globals from 'globals';
import tseslint from 'typescript-eslint';

/** Couleurs en dur : hex complet dans une chaîne, valeur arbitraire Tailwind `[#…]`, fonctions de couleur. */
const HEX_ONLY = String.raw`/^\s*#(?:[0-9a-fA-F]{3,4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})\s*$/`;
const HEX_ARBITRARY = String.raw`/\[#[0-9a-fA-F]{3,8}\]/`;
const COLOR_FN = String.raw`/\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch)\(/`;
const COLOR_MESSAGE =
  'Couleur en dur interdite : utiliser un token de @graal/tokens (ex. bg-surface-1, text-muted-foreground).';

/** Textes d'interface en dur : au moins deux lettres consécutives dans du JSX. */
const LETTERS = String.raw`/[A-Za-zÀ-ÖØ-öø-ÿ]{2,}/`;
const I18N_MESSAGE = "Texte en dur interdit : passer par i18n (t('…')), cf. src/i18n/locales.";

const colorRules = [
  { selector: `Literal[value=${HEX_ONLY}]`, message: COLOR_MESSAGE },
  { selector: `Literal[value=${HEX_ARBITRARY}]`, message: COLOR_MESSAGE },
  { selector: `Literal[value=${COLOR_FN}]`, message: COLOR_MESSAGE },
  { selector: `TemplateElement[value.raw=${HEX_ARBITRARY}]`, message: COLOR_MESSAGE },
  { selector: `TemplateElement[value.raw=${COLOR_FN}]`, message: COLOR_MESSAGE },
];

const i18nRules = [
  { selector: `JSXText[value=${LETTERS}]`, message: I18N_MESSAGE },
  {
    selector: `JSXAttribute[name.name=/^(placeholder|title|alt|aria-label|aria-description|aria-placeholder)$/] > Literal[value=${LETTERS}]`,
    message: I18N_MESSAGE,
  },
];

export default tseslint.config(
  {
    ignores: [
      '**/dist/**',
      '**/node_modules/**',
      '**/coverage/**',
      '**/playwright-report/**',
      '**/test-results/**',
      '**/routeTree.gen.ts',
      'packages/api/src/generated/**',
      'apps/console/public/env.js',
      // Généré par `pnpm -C web/apps/console msw:init` (msw init) : jamais édité à la main.
      'apps/console/public/mockServiceWorker.js',
    ],
  },
  js.configs.recommended,
  ...tseslint.configs.recommended,
  {
    languageOptions: {
      ecmaVersion: 2023,
      globals: { ...globals.browser, ...globals.node },
    },
    rules: {
      'no-console': 'error',
      '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_', varsIgnorePattern: '^_' }],
      '@typescript-eslint/consistent-type-imports': ['error', { fixStyle: 'inline-type-imports' }],
    },
  },
  {
    files: ['apps/**/*.{ts,tsx}'],
    plugins: {
      'react-hooks': reactHooks,
      'react-refresh': reactRefresh,
      'jsx-a11y': jsxA11y,
    },
    rules: {
      ...reactHooks.configs.recommended.rules,
      ...jsxA11y.flatConfigs.recommended.rules,
      'react-refresh/only-export-components': ['warn', { allowConstantExport: true }],
      'no-restricted-syntax': ['error', ...colorRules, ...i18nRules],
    },
  },
  {
    // Composants shadcn vendorisés : couleurs toujours interdites, textes sr-only tolérés
    // (à traduire au fil de l'eau), export de variantes cva autorisé.
    files: ['apps/console/src/components/ui/**/*.tsx'],
    rules: {
      'no-restricted-syntax': ['error', ...colorRules],
      'react-refresh/only-export-components': 'off',
    },
  },
  {
    // Routes TanStack : `export const Route` + composant dans le même fichier.
    files: ['apps/console/src/routes/**/*.tsx'],
    rules: { 'react-refresh/only-export-components': 'off' },
  },
  {
    // Tests, e2e et configs : pas de règle i18n.
    files: ['**/*.test.{ts,tsx}', 'apps/*/e2e/**', 'apps/*/*.config.ts'],
    rules: { 'no-restricted-syntax': ['error', ...colorRules] },
  },
  {
    // packages/tokens est la SEULE source de couleurs du dépôt (y compris ses tests de contraste).
    files: ['packages/tokens/**/*.{ts,tsx,js,mjs}'],
    rules: { 'no-restricted-syntax': 'off' },
  },
);
