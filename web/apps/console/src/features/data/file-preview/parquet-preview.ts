// SPDX-License-Identifier: Apache-2.0
import { decompress } from 'fzstd';
import {
  parquetMetadataAsync,
  parquetReadObjects,
  type AsyncBuffer,
  type FileMetaData,
  parquetSchema,
  type CompressionCodec,
  type Compressors,
  type SchemaElement,
  type SchemaTree,
} from 'hyparquet';

/**
 * Parquet dans le navigateur, par hyparquet (JavaScript pur, sans dépendance, MIT) : schéma lu dans le
 * pied de page, puis les premières lignes. Aucun WebAssembly — `hyparquet-compressors` en tire un
 * (`hysnappy`), qui exigerait `'wasm-unsafe-eval'` dans la CSP de la console.
 *
 * Codecs : SNAPPY (intégré à hyparquet ; défaut de Spark, pyarrow, DuckDB), ZSTD (par `fzstd`, pur JS ;
 * défaut de Polars), UNCOMPRESSED. Pour les autres (GZIP, BROTLI, LZ4…), le schéma s'affiche quand même
 * — le pied de page n'est jamais compressé — et les lignes sont déclarées indisponibles, codec nommé.
 *
 * Le fichier est un `AsyncBuffer` : un `ArrayBuffer` (fichier entier, backend sans `Range`) ou un
 * `RangedFile` (`ranged-file.ts`), lu par plages — le pied de page, puis la plage des seuls groupes de lignes
 * qui portent les premières lignes, d'UNE requête (`prefetch`). `rowBudget` borne cette seconde lecture : un
 * premier groupe de lignes plus gros (128 Mio chez Spark par défaut) n'est pas tiré, le schéma s'affiche seul.
 *
 * Ce module est chargé À LA DEMANDE (`import()` dans `load-preview.ts`) : hyparquet et fzstd n'entrent
 * pas dans le bundle des pages.
 */

const COMPRESSORS: Compressors = {
  ZSTD: (input, outputLength) => decompress(input, new Uint8Array(outputLength)),
};
const READABLE: ReadonlySet<CompressionCodec> = new Set(['UNCOMPRESSED', 'SNAPPY', 'ZSTD']);

export type ParquetColumn = { name: string; type: string; nullable: boolean };

export type ParquetPreview = {
  columns: ParquetColumn[];
  /** Lignes affichées, valeurs déjà mises en texte (bigint, dates, objets imbriqués). */
  rows: string[][];
  totalRows: number;
  rowGroups: number;
  createdBy?: string;
  /** Codecs que l'aperçu ne sait pas lire : les lignes ne sont alors pas lues. */
  unreadableCodecs: string[];
  /** Octets qu'il aurait fallu lire pour les premières lignes, au-delà du budget : elles ne sont pas lues. */
  rowsTooLarge?: number;
};

/** Ce qu'il faut lire pour les `maxRows` premières lignes : les premiers groupes, en une plage d'octets. */
export function firstRowsSpan(metadata: FileMetaData, maxRows: number): { start: number; end: number } {
  let start = Number.POSITIVE_INFINITY;
  let end = 0;
  let rows = 0;
  for (const group of metadata.row_groups) {
    if (rows >= maxRows) break;
    for (const column of group.columns) {
      const meta = column.meta_data;
      if (!meta) continue;
      const first = Number(meta.dictionary_page_offset ?? meta.data_page_offset);
      start = Math.min(start, first);
      end = Math.max(end, first + Number(meta.total_compressed_size));
    }
    rows += Number(group.num_rows);
  }
  return Number.isFinite(start) ? { start, end } : { start: 0, end: 0 };
}

type Prefetchable = AsyncBuffer & { prefetch?: (start: number, end: number) => Promise<void> };

/** Le type d'une colonne tel qu'un ingénieur data le lit : type logique d'abord, physique sinon. */
export function columnType(element: SchemaElement): string {
  const logical = element.logical_type;
  if (logical) {
    if (logical.type === 'DECIMAL') return `DECIMAL(${logical.precision}, ${logical.scale})`;
    if (logical.type === 'TIMESTAMP' || logical.type === 'TIME') return `${logical.type} (${logical.unit})`;
    if (logical.type === 'INTEGER') return `${logical.isSigned ? 'INT' : 'UINT'}${logical.bitWidth}`;
    return logical.type;
  }
  if (element.converted_type) return element.converted_type === 'UTF8' ? 'STRING' : element.converted_type;
  return element.type ?? (element.num_children ? 'GROUP' : '—');
}

function columnsOf(tree: SchemaTree): ParquetColumn[] {
  return tree.children.map((child) => ({
    name: child.element.name,
    type:
      child.children.length > 0
        ? `${columnType(child.element)} · ${child.children.length}`
        : columnType(child.element),
    nullable: child.element.repetition_type !== 'REQUIRED',
  }));
}

/** Une valeur Parquet en texte, sans jamais l'interpréter comme du balisage. */
export function cellText(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'bigint') return value.toString();
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? '' : value.toISOString();
  // Octets bruts : en hexadécimal (16 premiers), sans libellé à traduire.
  if (value instanceof Uint8Array)
    return `0x${[...value.subarray(0, 16)].map((byte) => byte.toString(16).padStart(2, '0')).join('')}${value.length > 16 ? '…' : ''}`;
  if (typeof value === 'object')
    return JSON.stringify(value, (_key, inner: unknown) =>
      typeof inner === 'bigint' ? inner.toString() : inner,
    );
  return String(value);
}

export async function readParquetPreview(
  file: Prefetchable,
  maxRows: number,
  { rowBudget }: { rowBudget?: number } = {},
): Promise<ParquetPreview> {
  const metadata = await parquetMetadataAsync(file);
  const columns = columnsOf(parquetSchema(metadata));
  const codecs = new Set(
    metadata.row_groups.flatMap((group) => group.columns.map((column) => column.meta_data?.codec)),
  );
  const unreadableCodecs = [...codecs].filter(
    (codec): codec is CompressionCodec => codec !== undefined && !READABLE.has(codec),
  );
  const totalRows = Number(metadata.num_rows);
  let rows: string[][] = [];
  let rowsTooLarge: number | undefined;
  if (unreadableCodecs.length === 0 && totalRows > 0) {
    const span = firstRowsSpan(metadata, maxRows);
    if (rowBudget !== undefined && span.end - span.start > rowBudget) rowsTooLarge = span.end - span.start;
    else {
      // Une seule requête pour tout ce que hyparquet va demander ensuite, colonne par colonne.
      await file.prefetch?.(span.start, span.end);
      const objects = await parquetReadObjects({
        file,
        metadata,
        rowStart: 0,
        rowEnd: Math.min(maxRows, totalRows),
        compressors: COMPRESSORS,
      });
      rows = objects.map((row) => columns.map((column) => cellText(row[column.name])));
    }
  }
  return {
    columns,
    rows,
    totalRows,
    rowGroups: metadata.row_groups.length,
    ...(metadata.created_by ? { createdBy: metadata.created_by } : {}),
    unreadableCodecs,
    ...(rowsTooLarge === undefined ? {} : { rowsTooLarge }),
  };
}
