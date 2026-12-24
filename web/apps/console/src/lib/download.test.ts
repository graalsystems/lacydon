// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { REVOKE_DELAY_MS, saveBlob } from './download';

/**
 * jsdom does not implement object URLs: they are replaced for the duration of the test, then the original
 * is restored.
 */
const original = {
  create: Object.getOwnPropertyDescriptor(URL, 'createObjectURL'),
  revoke: Object.getOwnPropertyDescriptor(URL, 'revokeObjectURL'),
};
const restore = (name: 'createObjectURL' | 'revokeObjectURL', descriptor?: PropertyDescriptor) => {
  if (descriptor) Object.defineProperty(URL, name, descriptor);
  else Reflect.deleteProperty(URL, name);
};

describe('saveBlob — downloading a blob', () => {
  const revoke = vi.fn();
  let clicks: { download: string; href: string; attached: boolean }[] = [];

  beforeEach(() => {
    vi.useFakeTimers();
    clicks = [];
    revoke.mockReset();
    Object.defineProperty(URL, 'createObjectURL', { value: () => 'blob:console/1', configurable: true });
    Object.defineProperty(URL, 'revokeObjectURL', { value: revoke, configurable: true });
    // jsdom does not download (and logs "navigation not implemented"): we record the click.
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clicks.push({ download: this.download, href: this.href, attached: this.isConnected });
    });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
    restore('createObjectURL', original.create);
    restore('revokeObjectURL', original.revoke);
  });

  it('the URL is NOT revoked on click — only after the delay (Firefox, Safari)', () => {
    saveBlob(new Blob(['code;nom\n']), 'stations-meteo.csv');
    expect(clicks).toEqual([{ download: 'stations-meteo.csv', href: 'blob:console/1', attached: true }]);
    expect(revoke).not.toHaveBeenCalled();
    vi.advanceTimersByTime(REVOKE_DELAY_MS - 1);
    expect(revoke).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:console/1');
  });

  it('the anchor does not stay in the document', () => {
    saveBlob(new Blob(['x']), 'a.txt');
    expect(document.querySelectorAll('a[download]')).toHaveLength(0);
  });

  it('a click that throws still detaches the anchor and releases the URL', () => {
    vi.mocked(HTMLAnchorElement.prototype.click).mockImplementation(() => {
      throw new Error('blocked');
    });
    expect(() => saveBlob(new Blob(['x']), 'a.txt')).toThrow('blocked');
    expect(document.querySelectorAll('a[download]')).toHaveLength(0);
    vi.advanceTimersByTime(REVOKE_DELAY_MS);
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:console/1');
  });
});
