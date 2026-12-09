// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest';
import { paddedParquet, previewContent, previewFile } from '@/mocks/file-preview-fixtures';
import { fromBytes, requestedRange, type VirtualFile } from '@/mocks/ranged-response';
import { readHead, type DownloadSource } from './capped-read';
import { loadPreview } from './load-preview';
import { readParquetPreview } from './parquet-preview';
import { detectPreviewFormat, PREVIEW_LIMITS } from './preview-kind';

const SOURCE: DownloadSource = {
  url: '/buckets/bkt_1/data?download',
  params: { path: 'rapports/gros.parquet' },
  headers: { Accept: 'application/octet-stream' },
};

/**
 * Un serveur qui sert `Range` comme le backend depuis le 2026-10-30 (206 / 416), et COMPTE les octets
 * réellement émis et les en-têtes `Range` reçus : la preuve qu'un aperçu ne tire que ce qu'il demande.
 * `ranges: false` : un backend d'AVANT, qui ignore `Range` et sert l'objet entier en flux.
 */
function rangeServer(file: VirtualFile, { ranges = true, chunk = 64 * 1024 } = {}) {
  const sent = { bytes: 0, cancelled: 0 };
  const asked: (string | null)[] = [];
  const impl = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
    const header = new Headers(init?.headers).get('Range');
    asked.push(header);
    const range = ranges ? requestedRange(header, file.size) : undefined;
    if (range === 'unsatisfiable')
      return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${file.size}` } });
    const [start, end] = range ? [range.first, range.last + 1] : [0, file.size];
    let offset = start;
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (offset >= end) return controller.close();
        const part = file.slice(offset, Math.min(end, offset + chunk));
        offset += part.length;
        sent.bytes += part.length;
        controller.enqueue(part);
      },
      cancel() {
        sent.cancelled += 1;
      },
    });
    return new Response(body, {
      status: range ? 206 : 200,
      headers: {
        'Content-Type': 'application/octet-stream',
        ...(range ? { 'Content-Range': `bytes ${range.first}-${range.last}/${file.size}` } : {}),
      },
    });
  });
  return { impl: impl as unknown as typeof fetch, sent, asked };
}

describe('plages d’octets — la règle du serveur (mock, miroir de ByteRange du backend)', () => {
  it('une plage simple, un suffixe, une fin ramenée ; 416 hors de l’objet ; le reste ignoré', () => {
    expect(requestedRange('bytes=0-99', 1000)).toEqual({ first: 0, last: 99 });
    expect(requestedRange('bytes=-8', 1000)).toEqual({ first: 992, last: 999 });
    expect(requestedRange('bytes=-5000', 1000)).toEqual({ first: 0, last: 999 });
    expect(requestedRange('bytes=990-5000', 1000)).toEqual({ first: 990, last: 999 });
    expect(requestedRange('bytes=1000-', 1000)).toBe('unsatisfiable');
    expect(requestedRange('bytes=-0', 1000)).toBe('unsatisfiable');
    expect(requestedRange('bytes=0-9', 0)).toBe('unsatisfiable');
    for (const ignored of [null, 'bytes=0-1,4-5', 'items=0-9', 'bytes=9-5', 'bytes=-'])
      expect(requestedRange(ignored, 1000)).toBeUndefined();
  });
});

describe('aperçu par plages', () => {
  it('texte : `Range: bytes=0-(512 Kio - 1)`, 206, tronqué — le serveur n’émet que la plage', async () => {
    const content = previewContent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv');
    const server = rangeServer(fromBytes(content));
    const read = await readHead(SOURCE, PREVIEW_LIMITS.text, { fetchImpl: server.impl });
    expect(server.asked).toEqual([`bytes=0-${PREVIEW_LIMITS.text - 1}`]);
    expect(read.truncated).toBe(true);
    expect(read.bytes.length).toBe(PREVIEW_LIMITS.text);
    expect(server.sent.bytes).toBe(PREVIEW_LIMITS.text);
  });

  it('texte entier plus petit que le plafond : 206 non tronqué ; objet vide : 416 → aperçu vide', async () => {
    const small = await readHead(SOURCE, 1024, {
      fetchImpl: rangeServer(fromBytes(new Uint8Array([0x61, 0x0a]))).impl,
    });
    expect(small).toEqual({ bytes: new Uint8Array([0x61, 0x0a]), truncated: false });
    const empty = await loadPreview({ name: 'vide.txt', size: 0 }, detectPreviewFormat('vide.txt'), SOURCE, {
      fetchImpl: rangeServer(fromBytes(new Uint8Array())).impl,
    });
    expect(empty).toMatchObject({ kind: 'text', empty: true, truncated: false });
  });

  it('Parquet de ~40 Mio : schéma + 100 lignes en DEUX requêtes (pied de page, premiers groupes), < 1 Mio tiré', async () => {
    const big = previewFile('mesures-2019-2025.zstd.parquet');
    expect(big.size).toBeGreaterThan(PREVIEW_LIMITS.parquet);
    const server = rangeServer(big);
    const result = await loadPreview(
      { name: 'mesures-2019-2025.zstd.parquet', size: big.size },
      detectPreviewFormat('mesures-2019-2025.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind).toBe('parquet');
    if (result.kind !== 'parquet') return;
    expect(result.parquet.totalRows).toBe(240);
    expect(result.parquet.rows).toHaveLength(100);
    expect(result.parquet.rows[0]?.slice(0, 3)).toEqual([
      '1000000',
      '2025-01-06T00:00:00.000Z',
      'Auvergne-Rhône-Alpes',
    ]);
    expect(server.asked[0]).toBe(`bytes=-${PREVIEW_LIMITS.parquetTail}`);
    expect(server.asked).toHaveLength(2);
    expect(server.asked[1]).toMatch(/^bytes=\d+-\d+$/u);
    expect(result.transfer).toEqual({ read: server.sent.bytes, size: big.size, requests: 2 });
    expect(server.sent.bytes).toBeLessThan(1024 * 1024);
  });

  it('petit Parquet (< 512 Kio) : la plage suffixe le rend entier, aucune seconde requête', async () => {
    const server = rangeServer(fromBytes(previewContent('echantillon.snappy.parquet')));
    const result = await loadPreview(
      { name: 'echantillon.snappy.parquet' },
      detectPreviewFormat('echantillon.snappy.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind === 'parquet' && result.parquet.rows).toHaveLength(100);
    expect(server.asked).toHaveLength(1);
  });

  it('backend SANS Range (200) : Parquet de taille connue > 32 Mio refusé, connexion coupée aussitôt', async () => {
    const big = previewFile('mesures-2019-2025.zstd.parquet');
    const server = rangeServer(big, { ranges: false });
    const result = await loadPreview(
      { name: 'mesures-2019-2025.zstd.parquet', size: big.size },
      detectPreviewFormat('mesures-2019-2025.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result).toEqual({ kind: 'unavailable', reason: 'tooLarge', limit: PREVIEW_LIMITS.parquet });
    expect(server.sent.bytes).toBeLessThan(2 * 64 * 1024);
  });

  it('backend SANS Range (200) : petit Parquet lu entier, comme avant (sans mesure de transfert)', async () => {
    const server = rangeServer(fromBytes(previewContent('echantillon.zstd.parquet')), { ranges: false });
    const result = await loadPreview(
      { name: 'echantillon.zstd.parquet' },
      detectPreviewFormat('echantillon.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind === 'parquet' && result.parquet.rows).toHaveLength(100);
    expect(result.kind === 'parquet' && result.transfer).toBeUndefined();
  });

  it('premiers groupes de lignes au-delà du budget : schéma seul, lignes non tirées', async () => {
    const big = paddedParquet(previewContent('echantillon.zstd.parquet'), 1024);
    const tail = big.slice(0, big.size).buffer as ArrayBuffer;
    const preview = await readParquetPreview(tail, 100, { rowBudget: 16 });
    expect(preview.columns.length).toBeGreaterThan(3);
    expect(preview.rows).toEqual([]);
    expect(preview.rowsTooLarge).toBeGreaterThan(16);
  });

  it('pas un Parquet (pied sans PAR1) : « contenu invalide », sans seconde requête', async () => {
    const server = rangeServer(fromBytes(new TextEncoder().encode('PAR1 pas du tout un parquet')));
    const result = await loadPreview(
      { name: 'casse.parquet' },
      detectPreviewFormat('casse.parquet'),
      SOURCE,
      {
        fetchImpl: server.impl,
      },
    );
    expect(result).toEqual({ kind: 'unavailable', reason: 'invalid' });
    expect(server.asked).toHaveLength(1);
  });
});
