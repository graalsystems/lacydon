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
 * Parquet in the browser, with hyparquet (pure JavaScript, no dependency, MIT): schema read from the
 * footer, then the first rows. No WebAssembly — `hyparquet-compressors` pulls one in
 * (`hysnappy`), which would require `'wasm-unsafe-eval'` in the console's CSP.
 *
 * Codecs: SNAPPY (built into hyparquet; default of Spark, pyarrow, DuckDB), ZSTD (through `fzstd`, pure JS;
 * default of Polars), UNCOMPRESSED. For the others (GZIP, BROTLI, LZ4…), the schema is still displayed
 * — the footer is never compressed — and the rows are declared unavailable, codec named.
 *
 * The file is an `AsyncBuffer`: an `ArrayBuffer` (whole file, backend without `Range`) or a
 * `RangedFile` (`ranged-file.ts`), read by ranges — the footer, then the range of only the row groups
 * that carry the first rows, in ONE request (`prefetch`). `rowBudget` bounds this second read: a
 * larger first row group (128 MiB by default with Spark) is not pulled, the schema is displayed alone.
 *
 * This module is loaded ON DEMAND (`import()` in `load-preview.ts`): hyparquet and fzstd do not
 * enter the pages' bundle.
 */

const COMPRESSORS: Compressors = {
  ZSTD: (input, outputLength) => decompress(input, new Uint8Array(outputLength)),
};
const READABLE: ReadonlySet<CompressionCodec> = new Set(['UNCOMPRESSED', 'SNAPPY', 'ZSTD']);

export type ParquetColumn = { name: string; type: string; nullable: boolean };

export type ParquetPreview = {
  columns: ParquetColumn[];
  /** Rows displayed, values already turned into text (bigint, dates, nested objects). */
  rows: string[][];
  totalRows: number;
  rowGroups: number;
  createdBy?: string;
  /** Codecs the preview cannot read: the rows are then not read. */
  unreadableCodecs: string[];
  /** Bytes that would have had to be read for the first rows, beyond the budget: they are not read. */
  rowsTooLarge?: number;
};

/** What must be read for the first `maxRows` rows: the first groups, in one byte range. */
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

/** A column's type as a data engineer reads it: logical type first, physical otherwise. */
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

/** A Parquet value as text, without ever interpreting it as markup. */
export function cellText(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'bigint') return value.toString();
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? '' : value.toISOString();
  // Raw bytes: in hexadecimal (first 16), without a label to translate.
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
      // A single request for everything hyparquet will ask for next, column by column.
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
