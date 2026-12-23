// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import type { ContractBridge } from './bridge-api';
import { BridgeClientFiles } from './bridge-client-files';

const saveBlob = vi.hoisted(() => vi.fn<(blob: Blob, filename: string) => void>());
vi.mock('@/lib/download', () => ({ saveBlob }));

const XML = {
  'core-site.xml':
    '<configuration><property><name>fs.defaultFS</name><value>s3a://energie-demo</value></property></configuration>',
  'yarn-site.xml': '<configuration/>',
  'mapred-site.xml': '<configuration/>',
};
const bridge = (configuration: Record<string, string>): ContractBridge => ({
  id: 'brg_yarn_cdh_nantes',
  type: 'yarn',
  configuration,
  metadata: { bucket: 'energie-demo' },
});

describe('YARN bridge: Client files tab', () => {
  afterEach(() => saveBlob.mockReset());

  it('each XML downloads as application/xml, under its name', async () => {
    renderWithProviders(<BridgeClientFiles bridge={bridge(XML)} />);
    fireEvent.click(screen.getByTestId('bridge-download-core-site.xml'));
    expect(saveBlob).toHaveBeenCalledTimes(1);
    const [blob, filename] = saveBlob.mock.calls[0]!;
    expect(filename).toBe('core-site.xml');
    expect(blob.type).toBe('application/xml');
    expect(await blob.text()).toBe(XML['core-site.xml']);
    expect(screen.getByTestId('bridge-download-yarn-site.xml')).toBeDefined();
    expect(screen.getByTestId('bridge-download-mapred-site.xml')).toBeDefined();
    // The usage insert names the two variables and the bridge bucket.
    expect(screen.getByTestId('bridge-usage').textContent).toContain('HADOOP_TOKEN_FILE_LOCATION');
    expect(screen.getByTestId('bridge-usage').textContent).toContain('s3a://energie-demo/input');
  });

  it('the returned token downloads as BYTES decoded from base64, application/octet-stream', async () => {
    const base64 = btoa('HDTS\u0000\u0001\u00ff');
    renderWithProviders(<BridgeClientFiles bridge={bridge({ ...XML, 'graal-yarn.tokens': base64 })} />);
    expect(screen.queryByTestId('bridge-token-missing')).toBeNull();
    fireEvent.click(screen.getByTestId('bridge-download-tokens'));
    const [blob, filename] = saveBlob.mock.calls[0]!;
    expect(filename).toBe('graal-yarn.tokens');
    expect(blob.type).toBe('application/octet-stream');
    expect([...new Uint8Array(await blob.arrayBuffer())]).toEqual([0x48, 0x44, 0x54, 0x53, 0x00, 0x01, 0xff]);
  });

  it('the S3 keys follow the token: downloaded as text/plain, never displayed', async () => {
    const env = 'AWS_ACCESS_KEY_ID=DUMMY\nAWS_SECRET_ACCESS_KEY=dummy-key\n';
    renderWithProviders(
      <BridgeClientFiles
        bridge={bridge({ ...XML, 'graal-yarn.tokens': btoa('HDTS'), 'graal-s3.env': env })}
      />,
    );
    expect(screen.getByTestId('bridge-client-files').textContent).not.toContain('dummy-key');
    expect(screen.queryByTestId('bridge-configuration')).toBeNull();
    expect(screen.getByTestId('bridge-usage').textContent).toContain('graal-s3.env');
    fireEvent.click(screen.getByTestId('bridge-download-s3'));
    const [blob, filename] = saveBlob.mock.calls[0]!;
    expect(filename).toBe('graal-s3.env');
    expect(blob.type).toBe('text/plain');
    expect(await blob.text()).toBe(env);
  });

  it('token without S3 keys (identity without permission on the bucket): a message, no button', () => {
    renderWithProviders(<BridgeClientFiles bridge={bridge({ ...XML, 'graal-yarn.tokens': btoa('HDTS') })} />);
    expect(screen.queryByTestId('bridge-download-s3')).toBeNull();
    expect(screen.getByTestId('bridge-s3-missing').textContent).toBe(i18n.t('admin.bridges.files.s3Missing'));
  });

  it('without a token (insufficient permissions): no button, a message', () => {
    renderWithProviders(<BridgeClientFiles bridge={bridge(XML)} />);
    expect(screen.queryByTestId('bridge-download-tokens')).toBeNull();
    expect(screen.getByTestId('bridge-token-missing').textContent).toBe(
      i18n.t('admin.bridges.files.tokenMissing'),
    );
  });

  it('an unreadable token is never offered as is', () => {
    renderWithProviders(<BridgeClientFiles bridge={bridge({ ...XML, 'graal-yarn.tokens': '###' })} />);
    fireEvent.click(screen.getByTestId('bridge-download-tokens'));
    expect(saveBlob).not.toHaveBeenCalled();
  });
});
