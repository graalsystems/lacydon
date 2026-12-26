// SPDX-License-Identifier: Apache-2.0
/**
 * Declarative description of a field. `ResourceForm` can render these types and only
 * these: a porting screen describes its fields, it does not write `<input>`.
 *
 * `label` and `description` arrive **already translated** (the job type registry receives `t`
 * as a parameter): no hard-coded text can therefore get in this way.
 */
export type FieldOption = { value: string; label: string };

export type FieldKind =
  | 'text'
  | 'textarea'
  | 'number'
  /** A calendar day, `YYYY-MM-DD` (the browser's date picker). */
  | 'date'
  | 'select'
  | 'switch'
  /** `Record<string, string>` — labels, variables d'environnement, `--conf` Spark. */
  | 'keyvalue'
  /** `string[]` — positional parameters, additional files. */
  | 'list'
  /** `string[]` — a script, one line per entry (contract `BashOptions.lines`). */
  | 'script'
  /** Validated cron expression (`validateCron`). */
  | 'cron'
  /**
   * Secret value entered once (value of a secret, initial password, `client_secret`):
   * masked field, without autofill or spell checker. The form never receives it from the
   * server — a secret is entered, it is not read back. With `multiline`, a text of several lines
   * pasted or imported (a private key) keeps its lines.
   */
  | 'secret'
  /**
   * Long monospaced text, typed OR imported from a file read in the browser (kubeconfig,
   * certificate, public key). The file only leaves the workstation in the form's request;
   * nothing is logged. `accept` restricts the picker (`.yaml,.kubeconfig`), beyond
   * `TEXTFILE_MAX_BYTES` the import is refused (field error `fileTooLarge`).
   */
  | 'textfile'
  /**
   * `Record<string, string>[]` — a list of ROWS with fixed columns (`columns`), each a choice
   * (`select`) or an input (`text`): the linked connections of a job (connection, role, prefix, ADR 0109).
   * `max` bounds the number of rows. An entirely empty row stays displayed while it is being typed;
   * `toPayload` decides whether to emit it or not.
   */
  | 'rows';

/** A column of a `rows` field. */
export type FieldColumn = {
  name: string;
  /** Already translated label (accessible column header, `aria-label` of each control). */
  label: string;
  kind: 'select' | 'text';
  options?: FieldOption[];
  placeholder?: string;
  /** Monospaced input (identifier, variable prefix). */
  mono?: boolean;
  /** Value of the cell of an added row (default: empty). */
  initial?: string;
};

export type FieldSpec = {
  name: string;
  kind: FieldKind;
  label: string;
  description?: string;
  placeholder?: string;
  required?: boolean;
  options?: FieldOption[];
  rows?: number;
  min?: number;
  max?: number;
  /** Field hidden while the condition is false (replaces the legacy `*ngIf`). */
  visibleWhen?: (values: Record<string, unknown>) => boolean;
  /** Spans both columns of the grid. */
  wide?: boolean;
  /** `secret`: the value may hold several lines, and be imported from a file. */
  multiline?: boolean;
  /** `textfile` and `multiline` secret: extensions or MIME types offered by the file picker. */
  accept?: string;
  /** `rows`: the columns of each row. */
  columns?: FieldColumn[];
};

/** Maximum size of a file imported into a `textfile` field (1 MiB). */
export const TEXTFILE_MAX_BYTES = 1024 * 1024;

export const visibleFields = (fields: FieldSpec[], values: Record<string, unknown>): FieldSpec[] =>
  fields.filter((field) => !field.visibleWhen || field.visibleWhen(values));
