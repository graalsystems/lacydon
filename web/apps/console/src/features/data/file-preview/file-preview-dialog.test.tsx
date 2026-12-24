// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { previewContent } from '@/mocks/file-preview-fixtures';
import { renderWithProviders } from '@/test/render';
import { FilePreviewDialog } from './file-preview-dialog';

/** `fetch` that serves `content` in one block, whatever the URL. */
function serve(content: Uint8Array) {
  const impl = vi.fn(
    async () =>
      new Response(content as Uint8Array<ArrayBuffer>, {
        status: 200,
        headers: { 'Content-Type': 'application/octet-stream' },
      }),
  );
  vi.stubGlobal('fetch', impl);
  return impl;
}

const open = (name: string, size?: number) =>
  renderWithProviders(
    <FilePreviewDialog
      tenantId="energie-demo"
      file={{ name, size }}
      source={{ url: '/buckets/b/data?download', params: { path: name } }}
      onOpenChange={() => undefined}
      onDownload={() => undefined}
    />,
  );

describe('preview dialog', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    delete (window as { __graalPreviewXss?: unknown }).__graalPreviewXss;
  });

  it('a booby-trapped HTML is shown as SOURCE: no script, no image created', async () => {
    serve(previewContent('report.html'));
    open('report.html');
    const code = await screen.findByTestId('file-preview-text');
    expect(code.textContent).toContain("<script>window.__graalPreviewXss = 'html'</script>");
    const dialog = screen.getByTestId('file-preview');
    expect(dialog.querySelector('script, img, iframe')).toBeNull();
    expect((window as { __graalPreviewXss?: unknown }).__graalPreviewXss).toBeUndefined();
  });

  it('Parquet: schema and first rows as tables', async () => {
    serve(previewContent('sample.zstd.parquet'));
    open('sample.zstd.parquet');
    const schema = await screen.findByTestId('file-preview-parquet-schema');
    expect(schema.textContent).toContain('consommation_mw');
    expect(schema.textContent).toContain('TIMESTAMP_MILLIS');
    const rows = screen.getByTestId('file-preview-parquet-rows');
    expect(rows.querySelectorAll('tbody tr')).toHaveLength(100);
    expect(rows.textContent).toContain('Auvergne-Rhône-Alpes');
  });

  it('a type without preview says so, without a request, and keeps the Download button', async () => {
    const fetchImpl = serve(new Uint8Array([0x50, 0x4b]));
    open('tools-0.3.0-py3-none-any.whl');
    const unavailable = await screen.findByTestId('file-preview-unavailable');
    expect(unavailable.dataset['reason']).toBe('type');
    expect((screen.getByTestId('file-preview-download') as HTMLButtonElement).disabled).toBe(false);
    await waitFor(() => expect(fetchImpl).not.toHaveBeenCalled());
  });

  it('PDF: a frame on a blob: URL, without a sandbox attribute (Chromium PDF reader)', async () => {
    serve(previewContent('report.pdf'));
    const created = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:http://localhost/pdf');
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined);
    open('report.pdf');
    const frame = await screen.findByTestId('file-preview-pdf');
    expect(frame.getAttribute('src')).toBe('blob:http://localhost/pdf');
    expect((created.mock.calls[0]?.[0] as Blob).type).toBe('application/pdf');
    created.mockRestore();
  });
});
