// SPDX-License-Identifier: Apache-2.0
import { useQueryClient } from '@tanstack/react-query';
import { useEffect } from 'react';
import { ensureSession, useSession } from '@/auth/auth-store';
import { runtimeEnv } from '@/lib/env';
import { setPushLive } from './push-state';
import { queryKeys } from './queries';

export { isPushLive } from './push-state';

/**
 * The `/push` websocket of graal-api (debt 16 of `backend/CLAUDE.md`): the user's notifications
 * arrive as soon as they are written, instead of `GET /notifications` every 4 s.
 *
 * Protocol: `new WebSocket("wss://<API host>/push?tenant=<t>", ["graal.push.v1",
 * "graal.bearer." + token])` — a browser cannot set `Authorization` on a websocket;
 * the token travels in a subprotocol (never in the URL, which would end up in the ingress log).
 * Closings: **4001** at the token `exp` (we reconnect with the renewed token), **1008** for
 * a machine token (no new attempt).
 *
 * Each message invalidates the notifications query: the list remains that of
 * `GET /notifications`, a single data shape. While the websocket is open,
 * `notificationsQuery` stops polling; if it drops (501 of the switched-off module, network, proxy without
 * upgrade), polling resumes on its own — that is the fallback.
 */
export const PUSH_PROTOCOL = 'graal.push.v1';
export const PUSH_BEARER_PREFIX = 'graal.bearer.';
export const PUSH_TOKEN_EXPIRED = 4001;
export const PUSH_POLICY_VIOLATION = 1008;
const RETRY_MIN_MS = 2_000;
const RETRY_MAX_MS = 60_000;

/** `wss://<API host>/push?tenant=<t>` — the API may be relative (`/api/v1`) or absolute. */
export function pushUrl(apiUrl: string, tenant: string, page: string): string {
  const url = new URL(apiUrl, page);
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
  url.pathname = '/push';
  url.search = `?tenant=${encodeURIComponent(tenant)}`;
  url.hash = '';
  return url.toString();
}

/** Delay before the n-th retry: 2 s, 4 s, 8 s… capped at 60 s. */
export const retryDelay = (attempt: number): number => Math.min(RETRY_MAX_MS, RETRY_MIN_MS * 2 ** attempt);

type PushOptions = {
  url: string;
  tenant: string;
  token: string;
  /** A notification arrived, or the websocket state changed: re-read the list. */
  refresh: () => void;
  /** The server closed at token expiry: get a new one (it will restart the connection). */
  renew: () => void;
  socket?: (url: string, protocols: string[]) => WebSocket;
};

/** Opens the websocket, reopens it after a cut, and returns the function that stops it. */
export function connectPush(options: PushOptions): () => void {
  const open = options.socket ?? ((url, protocols) => new WebSocket(url, protocols));
  let disposed = false;
  let attempt = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let socket: WebSocket | undefined;

  const setLive = (value: boolean) => {
    // Re-read on every switch: when going to "open", catch up on what arrived before; when
    // falling back, restart polling (TanStack only re-evaluates `refetchInterval` after a fetch).
    if (setPushLive(options.tenant, value)) options.refresh();
  };

  const connect = () => {
    socket = open(options.url, [PUSH_PROTOCOL, PUSH_BEARER_PREFIX + options.token]);
    socket.onopen = () => {
      attempt = 0;
      setLive(true);
    };
    socket.onmessage = () => options.refresh();
    socket.onclose = (event) => {
      socket = undefined;
      setLive(false);
      if (disposed || event.code === PUSH_POLICY_VIOLATION) return;
      if (event.code === PUSH_TOKEN_EXPIRED) {
        options.renew();
        return;
      }
      timer = setTimeout(connect, retryDelay(attempt++));
    };
  };

  connect();
  return () => {
    disposed = true;
    clearTimeout(timer);
    if (socket) {
      socket.onclose = null;
      socket.close(1000);
    }
    setLive(false);
  };
}

/**
 * Wires `/push` for the current tenant (called once, by the console shell). A renewed token
 * changes the session: the effect closes the old websocket and opens one with the new token.
 * In mocks mode (MSW), no websocket: MSW does not serve them, polling remains the path.
 */
export function useNotificationsPush(tenantId: string): void {
  const queryClient = useQueryClient();
  const session = useSession();
  const token = session?.tenantId === tenantId ? session.accessToken : '';

  useEffect(() => {
    if (!token || runtimeEnv().mocks || typeof WebSocket === 'undefined') return;
    return connectPush({
      url: pushUrl(runtimeEnv().apiUrl, tenantId, window.location.href),
      tenant: tenantId,
      token,
      refresh: () => void queryClient.invalidateQueries({ queryKey: queryKeys.notifications(tenantId) }),
      renew: () => void ensureSession(tenantId),
    });
  }, [queryClient, tenantId, token]);
}
