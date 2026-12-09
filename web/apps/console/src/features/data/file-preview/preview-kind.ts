// SPDX-License-Identifier: Apache-2.0
/**
 * Aperçu d'un fichier (bucket, librairie) — la partie PURE : quel rendu pour quel fichier, et les
 * plafonds qui garantissent qu'un aperçu ne tire jamais un objet de plusieurs Go dans l'onglet.
 *
 * Le type se décide sur l'EXTENSION, puis sur le `content_type` des métadonnées ; jamais sur
 * l'en-tête de la réponse, ni sur ce que le contenu prétend être. Un contenu affiché est une donnée
 * utilisateur non fiable : aucun format n'est rendu en HTML/SVG dans le DOM (voir `file-preview.tsx`).
 */

export type PreviewKind = 'text' | 'json' | 'csv' | 'pdf' | 'image' | 'parquet' | 'unsupported';

export type PreviewFormat = {
  kind: PreviewKind;
  /** Étiquette du langage (`Python`, `SQL`…), purement informative : il n'y a pas de coloration. */
  language?: string;
};

/**
 * Plafonds de lecture, en octets.
 *
 * - Texte, code, JSON, CSV : lecture PARTIELLE — les premiers {@link PREVIEW_LIMITS.text} octets
 *   seulement, puis la requête est interrompue (`capped-read.ts`). Un CSV de 40 Mo s'ouvre donc
 *   aussi vite qu'un fichier de 4 Ko, tronqué et signalé comme tel.
 *   Demandés par `Range: bytes=0-…` (2026-10-30) : le serveur n'en lit pas plus au stockage.
 * - PDF, image : il faut le fichier ENTIER. Au-delà du plafond, pas de téléchargement du tout :
 *   « trop volumineux pour l'aperçu » et le bouton Télécharger.
 * - Parquet : lu PAR PLAGES (2026-10-30, `ranged-file.ts`) — les {@link PREVIEW_LIMITS.parquetTail}
 *   derniers octets (pied de page, schéma), puis les seuls premiers groupes de lignes ; au total
 *   {@link PREVIEW_LIMITS.parquet} au plus, quelle que soit la taille du fichier. Un backend sans `Range`
 *   (200) : le fichier ENTIER sous ce même plafond, comme avant, sinon « trop volumineux ».
 */
export const PREVIEW_LIMITS = {
  text: 512 * 1024,
  pdf: 20 * 1024 * 1024,
  image: 10 * 1024 * 1024,
  parquet: 32 * 1024 * 1024,
  /** Première lecture d'un Parquet par plages : celle que hyparquet fait pour son pied de page. */
  parquetTail: 512 * 1024,
} as const;

/** Lignes d'un CSV et d'un Parquet affichées au plus. */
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

/** Fichiers sans extension qui sont, par convention, du texte (`MLmodel` : le descripteur MLflow). */
const TEXT_NAMES: Record<string, string> = {
  dockerfile: 'Dockerfile',
  makefile: 'Makefile',
  license: '',
  readme: '',
  mlmodel: 'YAML',
};

const IMAGES = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp']);
const JSON_EXTENSIONS = new Set(['json', 'ipynb', 'geojson']);

/** Dernier segment d'un chemin, sans barre finale. */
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
  // `''` = texte brut : l'étiquette affichée est alors traduite (`filePreview.plainText`).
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

/** Le plafond de lecture du rendu, et s'il faut le fichier entier (sinon : lecture partielle). */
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

/** Taille annoncée par les métadonnées (une chaîne au contrat, un nombre en pratique). */
export function knownSize(size: number | string | null | undefined): number | undefined {
  if (size === null || size === undefined || size === '') return undefined;
  const value = Number(size);
  return Number.isFinite(value) && value >= 0 ? value : undefined;
}

// --- signatures --------------------------------------------------------------

const startsWith = (bytes: Uint8Array, signature: readonly number[], offset = 0) =>
  bytes.length >= offset + signature.length &&
  signature.every((byte, index) => bytes[offset + index] === byte);

/** `%PDF-` : un PDF sans sa signature n'est pas montré (il ne part jamais vers le lecteur). */
export const isPdf = (bytes: Uint8Array) => startsWith(bytes, [0x25, 0x50, 0x44, 0x46, 0x2d]);

/** `PAR1` en tête ET en pied. */
export const isParquet = (bytes: Uint8Array) =>
  bytes.length >= 12 &&
  startsWith(bytes, [0x50, 0x41, 0x52, 0x31]) &&
  startsWith(bytes, [0x50, 0x41, 0x52, 0x31], bytes.length - 4);

/**
 * Le type MIME d'une image, lu dans ses PREMIERS OCTETS — jamais dans l'en-tête de la réponse ni dans
 * l'extension : le blob montré porte ce type-là, et un contenu qui n'a aucune de ces signatures
 * (un SVG, du HTML renommé en `.png`) n'est pas affiché.
 */
export function imageMimeOf(bytes: Uint8Array): string | undefined {
  if (startsWith(bytes, [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])) return 'image/png';
  if (startsWith(bytes, [0xff, 0xd8, 0xff])) return 'image/jpeg';
  if (startsWith(bytes, [0x47, 0x49, 0x46, 0x38])) return 'image/gif';
  if (startsWith(bytes, [0x52, 0x49, 0x46, 0x46]) && startsWith(bytes, [0x57, 0x45, 0x42, 0x50], 8))
    return 'image/webp';
  return undefined;
}

/** Un octet nul dans les 8 premiers Kio : du binaire, pas du texte. */
export function looksBinary(bytes: Uint8Array): boolean {
  const end = Math.min(bytes.length, 8192);
  for (let index = 0; index < end; index += 1) if (bytes[index] === 0) return true;
  return false;
}

// --- texte -------------------------------------------------------------------

/**
 * Décode en UTF-8 (BOM retiré). Un texte TRONQUÉ s'arrête à la dernière fin de ligne complète : la
 * coupure à l'octet près laisserait une ligne (voire un caractère multi-octets) à moitié.
 */
export function decodeText(bytes: Uint8Array, truncated: boolean): string {
  // `TextDecoder` retire lui-même le BOM (`ignoreBOM: false` par défaut).
  const text = new TextDecoder('utf-8').decode(bytes);
  if (!truncated) return text;
  const lastBreak = text.lastIndexOf('\n');
  return lastBreak > 0 ? text.slice(0, lastBreak) : text;
}

/** JSON indenté sur deux espaces ; `undefined` si le texte n'est pas du JSON valide. */
export function prettyJson(text: string): string | undefined {
  try {
    return JSON.stringify(JSON.parse(text) as unknown, null, 2);
  } catch {
    return undefined;
  }
}

/**
 * Séparateur d'un CSV : `;` quand la première ligne en compte plus que de `,` (les exports
 * français, eco2mix compris, sont en point-virgule), sinon `,`. Un TSV est toujours en tabulation.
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
 * CSV (RFC 4180) : guillemets doubles, `""` échappé, séparateurs et sauts de ligne entre guillemets.
 * S'arrête après `maxRows` lignes (l'en-tête compris) ; `more` dit s'il en restait.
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
    // Une ligne vide (fin de fichier, ligne blanche) n'est pas une ligne de données.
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
