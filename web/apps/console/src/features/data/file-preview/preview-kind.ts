// SPDX-License-Identifier: Apache-2.0
/**
 * Preview of a file (bucket, library) — the PURE part: which rendering for which file, and the
 * caps that guarantee a preview never pulls a multi-GB object into the tab.
 *
 * The type is decided on the EXTENSION, then on the `content_type` of the metadata; never on
 * the response header, nor on what the content claims to be. Displayed content is untrusted user
 * data: no format is rendered as HTML/SVG in the DOM (see `file-preview.tsx`).
 */

export type PreviewKind = 'text' | 'json' | 'csv' | 'pdf' | 'image' | 'parquet' | 'unsupported';

export type PreviewFormat = {
  kind: PreviewKind;
  /** Language label (`Python`, `SQL`…), purely informative: there is no highlighting. */
  language?: string;
};

/**
 * Read caps, in bytes.
 *
 * - Text, code, JSON, CSV: PARTIAL read — only the first {@link PREVIEW_LIMITS.text} bytes,
 *   then the request is aborted (`capped-read.ts`). A 40 MB CSV thus opens
 *   as fast as a 4 KB file, truncated and flagged as such.
 *   Requested with `Range: bytes=0-…` (2026-10-30): the server does not read more from storage.
 * - PDF, image: the WHOLE file is needed. Beyond the cap, no download at all:
 *   "too large to preview" and the Download button.
 * - Parquet: read BY RANGES (2026-10-30, `ranged-file.ts`) — the last {@link PREVIEW_LIMITS.parquetTail}
 *   bytes (footer, schema), then only the first row groups; in total
 *   at most {@link PREVIEW_LIMITS.parquet}, whatever the file size. A backend without `Range`
 *   (200): the WHOLE file under this same cap, as before, otherwise "too large".
 */
export const PREVIEW_LIMITS = {
  text: 512 * 1024,
  pdf: 20 * 1024 * 1024,
  image: 10 * 1024 * 1024,
  parquet: 32 * 1024 * 1024,
  /** First read of a Parquet by ranges: the one hyparquet does for its footer. */
  parquetTail: 512 * 1024,
} as const;

/** At most this many rows of a CSV and a Parquet displayed. */
export const PREVIEW_ROWS = 100;

const LANGUAGES: Record<string, string> = {
  py: 'Python',
  pyi: 'Python',
  sql: 'SQL',
  sh: 'Shell',
  bash: 'Shell',
  zsh: 'Shell',
  yaml: 'YAML',
  yml: 'YAML',
  xml: 'XML',
  xsd: 'XML',
  xsl: 'XML',
  svg: 'SVG',
  html: 'HTML',
  htm: 'HTML',
  md: 'Markdown',
  markdown: 'Markdown',
  txt: '',
  log: '',
  toml: 'TOML',
  ini: 'INI',
  cfg: 'INI',
  conf: '',
  properties: 'Properties',
  env: '',
  r: 'R',
  scala: 'Scala',
  java: 'Java',
  kt: 'Kotlin',
  js: 'JavaScript',
  mjs: 'JavaScript',
  ts: 'TypeScript',
  css: 'CSS',
  jsonl: 'JSON Lines',
  ndjson: 'JSON Lines',
  sas: 'SAS',
  hql: 'SQL',
};

/** Files without an extension that are, by convention, text (`MLmodel`: the MLflow descriptor). */
const TEXT_NAMES: Record<string, string> = {
  dockerfile: 'Dockerfile',
  makefile: 'Makefile',
  license: '',
  readme: '',
  mlmodel: 'YAML',
};

const IMAGES = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp']);
const JSON_EXTENSIONS = new Set(['json', 'ipynb', 'geojson']);

/** Last segment of a path, without the trailing slash. */
export const baseName = (name: string) => name.replace(/\/+$/u, '').split('/').pop() ?? name;

export function extensionOf(name: string): string {
  const base = baseName(name).toLowerCase();
  const dot = base.lastIndexOf('.');
  return dot <= 0 ? '' : base.slice(dot + 1);
}

export function detectPreviewFormat(name: string, contentType?: string | null): PreviewFormat {
  const base = baseName(name).toLowerCase();
  const extension = extensionOf(name);
  if (extension === 'parquet' || extension === 'parq') return { kind: 'parquet' };
  if (extension === 'pdf') return { kind: 'pdf' };
  if (IMAGES.has(extension)) return { kind: 'image' };
  if (extension === 'csv') return { kind: 'csv', language: 'CSV' };
  if (extension === 'tsv') return { kind: 'csv', language: 'TSV' };
  if (JSON_EXTENSIONS.has(extension)) return { kind: 'json', language: 'JSON' };
  // `''` = plain text: the displayed label is then translated (`filePreview.plainText`).
  const language = extension ? LANGUAGES[extension] : TEXT_NAMES[base];
  if (language !== undefined) return language ? { kind: 'text', language } : { kind: 'text' };
  return fromContentType(contentType);
}

function fromContentType(contentType?: string | null): PreviewFormat {
  const type = (contentType ?? '').split(';')[0]?.trim().toLowerCase() ?? '';
  if (type === 'application/pdf') return { kind: 'pdf' };
  if (/^image\/(png|jpeg|gif|webp)$/u.test(type)) return { kind: 'image' };
  if (type === 'text/csv') return { kind: 'csv', language: 'CSV' };
  if (type === 'application/json' || type.endsWith('+json')) return { kind: 'json', language: 'JSON' };
  if (type === 'application/vnd.apache.parquet') return { kind: 'parquet' };
  if (
    type.startsWith('text/') ||
    type === 'application/xml' ||
    type.endsWith('+xml') ||
    type === 'application/yaml'
  )
    return { kind: 'text' };
  return { kind: 'unsupported' };
}

/** The read cap of the rendering, and whether the whole file is needed (otherwise: partial read). */
export function readPlan(kind: PreviewKind): { cap: number; whole: boolean } | undefined {
  switch (kind) {
    case 'text':
    case 'json':
    case 'csv':
      return { cap: PREVIEW_LIMITS.text, whole: false };
    case 'pdf':
      return { cap: PREVIEW_LIMITS.pdf, whole: true };
    case 'image':
      return { cap: PREVIEW_LIMITS.image, whole: true };
    case 'parquet':
      return { cap: PREVIEW_LIMITS.parquet, whole: true };
    default:
      return undefined;
  }
}

/** Size announced by the metadata (a string in the contract, a number in practice). */
export function knownSize(size: number | string | null | undefined): number | undefined {
  if (size === null || size === undefined || size === '') return undefined;
  const value = Number(size);
  return Number.isFinite(value) && value >= 0 ? value : undefined;
}

// --- signatures --------------------------------------------------------------

const startsWith = (bytes: Uint8Array, signature: readonly number[], offset = 0) =>
  bytes.length >= offset + signature.length &&
  signature.every((byte, index) => bytes[offset + index] === byte);

/** `%PDF-`: a PDF without its signature is not shown (it never goes to the viewer). */
export const isPdf = (bytes: Uint8Array) => startsWith(bytes, [0x25, 0x50, 0x44, 0x46, 0x2d]);

/** `PAR1` at the start AND at the end. */
export const isParquet = (bytes: Uint8Array) =>
  bytes.length >= 12 &&
  startsWith(bytes, [0x50, 0x41, 0x52, 0x31]) &&
  startsWith(bytes, [0x50, 0x41, 0x52, 0x31], bytes.length - 4);

/**
 * The MIME type of an image, read from its FIRST BYTES — never from the response header or
 * the extension: the displayed blob carries that type, and content with none of these signatures
 * (an SVG, HTML renamed to `.png`) is not displayed.
 */
export function imageMimeOf(bytes: Uint8Array): string | undefined {
  if (startsWith(bytes, [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])) return 'image/png';
  if (startsWith(bytes, [0xff, 0xd8, 0xff])) return 'image/jpeg';
  if (startsWith(bytes, [0x47, 0x49, 0x46, 0x38])) return 'image/gif';
  if (startsWith(bytes, [0x52, 0x49, 0x46, 0x46]) && startsWith(bytes, [0x57, 0x45, 0x42, 0x50], 8))
    return 'image/webp';
  return undefined;
}

/** A null byte in the first 8 KiB: binary, not text. */
export function looksBinary(bytes: Uint8Array): boolean {
  const end = Math.min(bytes.length, 8192);
  for (let index = 0; index < end; index += 1) if (bytes[index] === 0) return true;
  return false;
}

// --- text -------------------------------------------------------------------

/**
 * Decodes as UTF-8 (BOM removed). A TRUNCATED text stops at the last complete line end: cutting
 * at the exact byte would leave a line (or even a multibyte character) halved.
 */
export function decodeText(bytes: Uint8Array, truncated: boolean): string {
  // `TextDecoder` removes the BOM itself (`ignoreBOM: false` by default).
  const text = new TextDecoder('utf-8').decode(bytes);
  if (!truncated) return text;
  const lastBreak = text.lastIndexOf('\n');
  return lastBreak > 0 ? text.slice(0, lastBreak) : text;
}

/** JSON indented by two spaces; `undefined` if the text is not valid JSON. */
export function prettyJson(text: string): string | undefined {
  try {
    return JSON.stringify(JSON.parse(text) as unknown, null, 2);
  } catch {
    return undefined;
  }
}

/**
 * Separator of a CSV: `;` when the first line has more of them than `,` (French
 * exports, eco2mix included, use semicolons), otherwise `,`. A TSV is always tab-separated.
 */
export function csvDelimiter(text: string, language?: string): string {
  if (language === 'TSV') return '\t';
  const lineEnd = text.search(/\r?\n/u);
  const firstLine = lineEnd < 0 ? text : text.slice(0, lineEnd);
  const count = (char: string) => firstLine.split(char).length - 1;
  if (count('\t') > count(',') && count('\t') > count(';')) return '\t';
  return count(';') > count(',') ? ';' : ',';
}

/**
 * CSV (RFC 4180): double quotes, `""` escaped, separators and line breaks inside quotes.
 * Stops after `maxRows` rows (header included); `more` says whether some remained.
 */
export function parseCsv(
  text: string,
  delimiter: string,
  maxRows: number,
): { rows: string[][]; more: boolean } {
  const rows: string[][] = [];
  let row: string[] = [];
  let field = '';
  let quoted = false;
  let index = 0;
  const endRow = () => {
    row.push(field);
    field = '';
    // An empty line (end of file, blank line) is not a data row.
    if (!(row.length === 1 && row[0] === '')) rows.push(row);
    row = [];
  };
  while (index < text.length) {
    const char = text[index] as string;
    if (quoted) {
      if (char === '"') {
        if (text[index + 1] === '"') {
          field += '"';
          index += 1;
        } else quoted = false;
      } else field += char;
    } else if (char === '"' && field === '') quoted = true;
    else if (char === delimiter) {
      row.push(field);
      field = '';
    } else if (char === '\n' || char === '\r') {
      if (char === '\r' && text[index + 1] === '\n') index += 1;
      endRow();
      if (rows.length >= maxRows) return { rows, more: index + 1 < text.length };
    } else field += char;
    index += 1;
  }
  if (field !== '' || row.length > 0) endRow();
  return { rows: rows.slice(0, maxRows), more: rows.length > maxRows };
}
