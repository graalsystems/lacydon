// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import type { FieldOption, FieldSpec } from '@/components/patterns';
import { moduleChoice, type ConnectionKind } from './connection-api';

/**
 * ADR 0140: what a database kind of an add-on module says of its own fields. The help of the platform's fields
 * speaks of the platform's types ("Oracle: the service name"): a declared kind brings its own version of a field,
 * shown when it is the kind chosen. `choice` is the field that carries the kind: `type` on a connection, `engine`
 * on a warehouse.
 */
export const kindFields = (
  kinds: readonly ConnectionKind[],
  choice: 'type' | 'engine',
  describe: (kind: ConnectionKind) => FieldSpec | undefined,
): FieldSpec[] =>
  kinds.flatMap((kind) => {
    const field = describe(kind);
    return field ? [{ ...field, visibleWhen: (values) => values[choice] === moduleChoice(kind.id) }] : [];
  });

/** A field with its help, or without any when there is none to give. */
export const described = (field: FieldSpec, description: string | undefined): FieldSpec =>
  description === undefined ? field : { ...field, description };

/** What to know before using a kind: a driver to install, a kind nobody has tried on a real system. */
export function kindNote(t: TFunction, kind: ConnectionKind): string | undefined {
  const notes = [
    ...(kind.driver_present === false
      ? [
          t('connections.kinds.driverMissing'),
          ...(kind.driver_instructions ? [kind.driver_instructions] : []),
        ]
      : []),
    ...(kind.verified === false ? [t('connections.kinds.notVerified')] : []),
  ];
  // One line each: the module's instruction is written in English and stands apart.
  return notes.length > 0 ? notes.join('\n') : undefined;
}

/** The kind's own default port, one per encryption mode when they differ. */
export function kindPortHelp(t: TFunction, kind: ConnectionKind): string | undefined {
  const modes = kind.ssl_modes ?? [];
  if (new Set(modes.map((entry) => entry.default_port)).size > 1)
    return t('connections.kinds.portHelp', {
      ports: modes
        .map((entry) => `${entry.default_port} (${t(`connections.sslModes.${entry.mode}`)})`)
        .join(', '),
    });
  const port = modes[0]?.default_port ?? kind.default_port;
  return port === undefined ? undefined : t('connections.kinds.portHelp', { ports: String(port) });
}

/** The default port of one of the platform's own types: that one only. */
export const builtinPortHelp = (t: TFunction, type: string, port: number): string =>
  t(type === 'oracle' ? 'connections.kinds.portHelpOracle' : 'connections.kinds.portHelp', {
    ports: String(port),
  });

/** The encryption modes the kind has, and nothing else; `default` names the one used without a choice. */
export const kindSslOptions = (t: TFunction, kind: ConnectionKind): FieldOption[] => [
  {
    value: 'default',
    label: kind.default_ssl_mode
      ? t('connections.kinds.sslDefault', { mode: t(`connections.sslModes.${kind.default_ssl_mode}`) })
      : t('connections.sslModes.default'),
  },
  ...(kind.ssl_modes ?? []).map((entry) => ({
    value: entry.mode,
    label: t(`connections.sslModes.${entry.mode}`),
  })),
];
