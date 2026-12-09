// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { REVOKE_DELAY_MS, saveBlob } from './download';

/** jsdom n'implémente pas les URL d'objet : on les remplace le temps du test, puis on rend l'original. */
const original = {
  create: Object.getOwnPropertyDescriptor(URL, 'createObjectURL'),
  revoke: Object.getOwnPropertyDescriptor(URL, 'revokeObjectURL'),
};
const restore = (name: 'createObjectURL' | 'revokeObjectURL', descriptor?: PropertyDescriptor) => {
  if (descriptor) Object.defineProperty(URL, name, descriptor);
  else Reflect.deleteProperty(URL, name);
};

describe('saveBlob — téléchargement d’un blob', () => {
  const revoke = vi.fn();
  let clicks: { download: string; href: string; attached: boolean }[] = [];

  beforeEach(() => {
    vi.useFakeTimers();
    clicks = [];
    revoke.mockReset();
    Object.defineProperty(URL, 'createObjectURL', { value: () => 'blob:console/1', configurable: true });
    Object.defineProperty(URL, 'revokeObjectURL', { value: revoke, configurable: true });
    // jsdom ne télécharge pas (et journalise « navigation non implémentée ») : on relève le clic.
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

  it('l’URL n’est PAS révoquée au clic — seulement après le délai (Firefox, Safari)', () => {
    saveBlob(new Blob(['code;nom\n']), 'stations-meteo.csv');
    expect(clicks).toEqual([{ download: 'stations-meteo.csv', href: 'blob:console/1', attached: true }]);
    expect(revoke).not.toHaveBeenCalled();
    vi.advanceTimersByTime(REVOKE_DELAY_MS - 1);
    expect(revoke).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:console/1');
  });

  it('l’ancre ne reste pas dans le document', () => {
    saveBlob(new Blob(['x']), 'a.txt');
    expect(document.querySelectorAll('a[download]')).toHaveLength(0);
  });

  it('un clic qui lève détache l’ancre et libère l’URL quand même', () => {
    vi.mocked(HTMLAnchorElement.prototype.click).mockImplementation(() => {
      throw new Error('bloqué');
    });
    expect(() => saveBlob(new Blob(['x']), 'a.txt')).toThrow('bloqué');
    expect(document.querySelectorAll('a[download]')).toHaveLength(0);
    vi.advanceTimersByTime(REVOKE_DELAY_MS);
    expect(revoke).toHaveBeenCalledExactlyOnceWith('blob:console/1');
  });
});
