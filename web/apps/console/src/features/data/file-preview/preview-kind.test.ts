// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  csvDelimiter,
  decodeText,
  detectPreviewFormat,
  imageMimeOf,
  isParquet,
  isPdf,
  knownSize,
  looksBinary,
  parseCsv,
  prettyJson,
  readPlan,
} from './preview-kind';

const bytes = (...values: number[]) => new Uint8Array(values);
const text = (value: string) => new TextEncoder().encode(value);

describe('aperçu — quel rendu pour quel fichier', () => {
  it('l’extension décide, puis le content_type des métadonnées', () => {
    expect(detectPreviewFormat('prepare_conso.py')).toEqual({ kind: 'text', language: 'Python' });
    expect(detectPreviewFormat('raw/a/agregats.SQL')).toEqual({ kind: 'text', language: 'SQL' });
    expect(detectPreviewFormat('export.xml')).toEqual({ kind: 'text', language: 'XML' });
    expect(detectPreviewFormat('requirements.txt')).toEqual({ kind: 'text' });
    expect(detectPreviewFormat('stats.json')).toEqual({ kind: 'json', language: 'JSON' });
    expect(detectPreviewFormat('regions.csv')).toEqual({ kind: 'csv', language: 'CSV' });
    expect(detectPreviewFormat('regions.tsv')).toEqual({ kind: 'csv', language: 'TSV' });
    expect(detectPreviewFormat('rapport.pdf')).toEqual({ kind: 'pdf' });
    expect(detectPreviewFormat('part-0.zstd.parquet')).toEqual({ kind: 'parquet' });
    expect(detectPreviewFormat('courbe.PNG')).toEqual({ kind: 'image' });
    expect(detectPreviewFormat('MLmodel')).toEqual({ kind: 'text', language: 'YAML' });
    expect(detectPreviewFormat('sans-extension', 'application/json')).toEqual({
      kind: 'json',
      language: 'JSON',
    });
    expect(detectPreviewFormat('_SUCCESS', 'application/octet-stream')).toEqual({ kind: 'unsupported' });
    expect(detectPreviewFormat('outils-0.3.0-py3-none-any.whl', 'application/octet-stream')).toEqual({
      kind: 'unsupported',
    });
  });

  it('HTML et SVG ne sont JAMAIS rendus : ils s’affichent en source (texte)', () => {
    expect(detectPreviewFormat('rapport.html').kind).toBe('text');
    expect(detectPreviewFormat('logo.svg').kind).toBe('text');
    expect(detectPreviewFormat('logo', 'image/svg+xml').kind).toBe('text');
  });

  it('plafonds : lecture partielle pour le texte, fichier entier plafonné pour PDF, image, Parquet', () => {
    expect(readPlan('text')).toEqual({ cap: 512 * 1024, whole: false });
    expect(readPlan('csv')?.whole).toBe(false);
    expect(readPlan('pdf')).toEqual({ cap: 20 * 1024 * 1024, whole: true });
    expect(readPlan('parquet')).toEqual({ cap: 32 * 1024 * 1024, whole: true });
    expect(readPlan('unsupported')).toBeUndefined();
    expect(knownSize('2048')).toBe(2048);
    expect(knownSize(null)).toBeUndefined();
    expect(knownSize('abc')).toBeUndefined();
  });

  it('signatures lues dans les octets, pas dans l’extension', () => {
    expect(isPdf(text('%PDF-1.4\n'))).toBe(true);
    expect(isPdf(text('<html>'))).toBe(false);
    expect(isParquet(text('PAR1........PAR1'))).toBe(true);
    expect(isParquet(text('PAR1'))).toBe(false);
    expect(imageMimeOf(bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))).toBe('image/png');
    expect(imageMimeOf(bytes(0xff, 0xd8, 0xff, 0xe0))).toBe('image/jpeg');
    expect(imageMimeOf(text('GIF89a'))).toBe('image/gif');
    expect(imageMimeOf(text('RIFF\0\0\0\0WEBP'))).toBe('image/webp');
    expect(imageMimeOf(text('<svg onload="x()">'))).toBeUndefined();
    expect(looksBinary(bytes(0x50, 0x4b, 0x03, 0x04, 0x00))).toBe(true);
    expect(looksBinary(text('print("é")'))).toBe(false);
  });

  it('un texte tronqué s’arrête à la dernière ligne complète', () => {
    expect(decodeText(bytes(0xef, 0xbb, 0xbf, 0x61, 0x0a, 0x62), false)).toBe('a\nb');
    expect(decodeText(text('a\nb\nincompl'), true)).toBe('a\nb');
  });

  it('JSON indenté, ou rien si invalide', () => {
    expect(prettyJson('{"a":[1,2]}')).toBe('{\n  "a": [\n    1,\n    2\n  ]\n}');
    expect(prettyJson('{"a":')).toBeUndefined();
  });

  it('CSV : séparateur deviné, guillemets RFC 4180, lignes plafonnées', () => {
    expect(csvDelimiter('a;b;c\n1;2;3')).toBe(';');
    expect(csvDelimiter('a,b\n1,2')).toBe(',');
    expect(csvDelimiter('a\tb', 'TSV')).toBe('\t');
    const parsed = parseCsv(
      'nom,commentaire\r\n"Dupont, Jean","il a dit ""bonjour""\nsur deux lignes"\n\nx,y\n',
      ',',
      10,
    );
    expect(parsed).toEqual({
      rows: [
        ['nom', 'commentaire'],
        ['Dupont, Jean', 'il a dit "bonjour"\nsur deux lignes'],
        ['x', 'y'],
      ],
      more: false,
    });
    expect(parseCsv('a\nb\nc\nd\n', ',', 2)).toEqual({ rows: [['a'], ['b']], more: true });
  });
});
