// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { connectPush, isPushLive, PUSH_BEARER_PREFIX, PUSH_PROTOCOL, pushUrl, retryDelay } from './push';

/** Un websocket factice : le test joue le serveur (ouverture, message, fermeture). */
class FakeSocket {
  static opened: FakeSocket[] = [];
  onopen: (() => void) | null = null;
  onmessage: (() => void) | null = null;
  onclose: ((event: { code: number }) => void) | null = null;
  closedWith: number | undefined;
  constructor(
    readonly url: string,
    readonly protocols: string[],
  ) {
    FakeSocket.opened.push(this);
  }
  close(code: number) {
    this.closedWith = code;
  }
}

const socket = (url: string, protocols: string[]) => new FakeSocket(url, protocols) as unknown as WebSocket;

function start(token = 'jeton-1') {
  const refresh = vi.fn();
  const renew = vi.fn();
  const stop = connectPush({
    url: 'wss://app.example/push?tenant=t1',
    tenant: 't1',
    token,
    refresh,
    renew,
    socket,
  });
  return { refresh, renew, stop, last: () => FakeSocket.opened.at(-1)! };
}

afterEach(() => {
  FakeSocket.opened = [];
  vi.useRealTimers();
});

describe('pushUrl', () => {
  it('suit l’hôte et le schéma de l’API, jamais le jeton', () => {
    expect(pushUrl('/api/v1', 'energie demo', 'https://app.dev.graal.systems/t/x')).toBe(
      'wss://app.dev.graal.systems/push?tenant=energie%20demo',
    );
    expect(pushUrl('http://localhost:8080/api/v1', 't1', 'http://localhost:5173/')).toBe(
      'ws://localhost:8080/push?tenant=t1',
    );
  });
});

describe('connectPush', () => {
  it('porte le jeton dans un sous-protocole, après graal.push.v1', () => {
    const { last, stop } = start();
    expect(last().protocols).toEqual([PUSH_PROTOCOL, PUSH_BEARER_PREFIX + 'jeton-1']);
    expect(last().url).not.toContain('jeton');
    stop();
  });

  it('coupe l’interrogation tant qu’il est ouvert, et relit la liste à chaque message', () => {
    const { last, refresh, stop } = start();
    expect(isPushLive('t1')).toBe(false);
    last().onopen!();
    expect(isPushLive('t1')).toBe(true);
    expect(refresh).toHaveBeenCalledTimes(1);
    last().onmessage!();
    expect(refresh).toHaveBeenCalledTimes(2);
    stop();
    expect(isPushLive('t1')).toBe(false);
    expect(last().closedWith).toBe(1000);
  });

  it('4001 (jeton expiré) : repli sur l’interrogation et demande d’un jeton neuf, sans réessayer avec l’ancien', () => {
    vi.useFakeTimers();
    const { last, refresh, renew, stop } = start();
    last().onopen!();
    last().onclose!({ code: 4001 });
    expect(isPushLive('t1')).toBe(false);
    expect(refresh).toHaveBeenCalledTimes(2);
    expect(renew).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(120_000);
    expect(FakeSocket.opened).toHaveLength(1);
    stop();
  });

  it('1008 (jeton machine) : aucun nouvel essai', () => {
    vi.useFakeTimers();
    const { last, renew, stop } = start();
    last().onclose!({ code: 1008 });
    vi.advanceTimersByTime(120_000);
    expect(FakeSocket.opened).toHaveLength(1);
    expect(renew).not.toHaveBeenCalled();
    stop();
  });

  it('coupure ordinaire : réessaie avec un délai croissant, l’interrogation tourne entre-temps', () => {
    vi.useFakeTimers();
    const { last, stop } = start();
    last().onclose!({ code: 1006 });
    vi.advanceTimersByTime(retryDelay(0) - 1);
    expect(FakeSocket.opened).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(FakeSocket.opened).toHaveLength(2);
    last().onclose!({ code: 1006 });
    vi.advanceTimersByTime(retryDelay(1));
    expect(FakeSocket.opened).toHaveLength(3);
    stop();
    vi.advanceTimersByTime(120_000);
    expect(FakeSocket.opened).toHaveLength(3);
  });

  it('plafonne le délai à 60 s', () => {
    expect(retryDelay(0)).toBe(2_000);
    expect(retryDelay(20)).toBe(60_000);
  });
});
