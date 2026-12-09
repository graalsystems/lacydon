// SPDX-License-Identifier: Apache-2.0
import type { LogLine } from '@/components/patterns';

/** `LogEntry` du contrat (`common-v100.yaml`) : horodatage, message, source, niveau. */
export type ContractLogEntry = { at?: string; message?: string; source?: string; level?: string };

/** Entrées du contrat → lignes du `LogViewer` (heure locale, source en préfixe, niveau lisible). */
export function toLogLines(entries: readonly ContractLogEntry[], locale: string): LogLine[] {
  const time = new Intl.DateTimeFormat(locale, {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  });
  return entries.map((entry) => {
    const level = entry.level && entry.level !== 'INFO' ? `${entry.level} ` : '';
    const source = entry.source ? `[${entry.source}] ` : '';
    return {
      ts: entry.at && !Number.isNaN(Date.parse(entry.at)) ? time.format(new Date(entry.at)) : '',
      text: `${level}${source}${entry.message ?? ''}`,
    };
  });
}
