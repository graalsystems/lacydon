// SPDX-License-Identifier: Apache-2.0
import { useQueryClient } from '@tanstack/react-query';
import { useEffect } from 'react';
import { ensureSession, useSession } from '@/auth/auth-store';
import { runtimeEnv } from '@/lib/env';
import { setPushLive } from './push-state';
import { queryKeys } from './queries';

export { isPushLive } from './push-state';

/**
 * Le websocket `/push` de graal-api (dette 16 de `backend/CLAUDE.md`) : les notifications de
 * l'utilisateur arrivent dès qu'elles sont écrites, au lieu de `GET /notifications` toutes les 4 s.
 *
 * Protocole : `new WebSocket("wss://<hôte de l'API>/push?tenant=<t>", ["graal.push.v1",
 * "graal.bearer." + jeton])` — un navigateur ne peut pas poser `Authorization` sur un websocket ;
 * le jeton voyage dans un sous-protocole (jamais dans l'URL, qui finirait au journal de l'ingress).
 * Fermetures : **4001** à l'`exp` du jeton (on reconnecte avec le jeton renouvelé), **1008** pour
 * un jeton machine (pas de nouvel essai).
 *
 * Chaque message invalide la requête des notifications : la liste reste celle de
 * `GET /notifications`, une seule forme de données. Tant que le websocket est ouvert,
 * `notificationsQuery` cesse d'interroger ; s'il tombe (501 du module coupé, réseau, proxy sans
 * upgrade), l'interrogation reprend d'elle-même — c'est le repli.
 */
export const PUSH_PROTOCOL = 'graal.push.v1';
export const PUSH_BEARER_PREFIX = 'graal.bearer.';
export const PUSH_TOKEN_EXPIRED = 4001;
export const PUSH_POLICY_VIOLATION = 1008;
const RETRY_MIN_MS = 2_000;
const RETRY_MAX_MS = 60_000;

/** `wss://<hôte de l'API>/push?tenant=<t>` — l'API peut être relative (`/api/v1`) ou absolue. */
export function pushUrl(apiUrl: string, tenant: string, page: string): string {
  const url = new URL(apiUrl, page);
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
  url.pathname = '/push';
  url.search = `?tenant=${encodeURIComponent(tenant)}`;
  url.hash = '';
  return url.toString();
}

/** Délai avant le n-ième nouvel essai : 2 s, 4 s, 8 s… plafonné à 60 s. */
export const retryDelay = (attempt: number): number => Math.min(RETRY_MAX_MS, RETRY_MIN_MS * 2 ** attempt);

type PushOptions = {
  url: string;
  tenant: string;
  token: string;
  /** Une notification est arrivée, ou l'état du websocket a changé : relire la liste. */
  refresh: () => void;
  /** Le serveur a fermé à l'expiration du jeton : en obtenir un neuf (il relancera la connexion). */
  renew: () => void;
  socket?: (url: string, protocols: string[]) => WebSocket;
};

/** Ouvre le websocket, le rouvre après une coupure, et rend la fonction qui l'arrête. */
export function connectPush(options: PushOptions): () => void {
  const open = options.socket ?? ((url, protocols) => new WebSocket(url, protocols));
  let disposed = false;
  let attempt = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let socket: WebSocket | undefined;

  const setLive = (value: boolean) => {
    // Relire à chaque bascule : en passant à « ouvert », rattraper ce qui est arrivé avant ; en
    // retombant, relancer l'interrogation (TanStack ne réévalue `refetchInterval` qu'après un fetch).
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
 * Branche `/push` pour le locataire courant (appelé une fois, par le shell de la console). Un jeton
 * renouvelé change la session : l'effet ferme l'ancien websocket et en ouvre un avec le nouveau.
 * En mode mocks (MSW), aucun websocket : MSW ne les sert pas, l'interrogation reste le chemin.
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
