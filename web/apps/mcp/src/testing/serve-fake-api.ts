// SPDX-License-Identifier: Apache-2.0
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { pathToFileURL } from 'node:url';
import { handleApi, handleToken, type FakeRequest } from './fake-api.ts';

/**
 * Serves the fake `graal-api` and the fake Keycloak on a real HTTP port.
 *
 * The unit tests go through MSW (`msw.ts`); this server exists for the "for real" exercise:
 * an MCP server that has never answered a call is not delivered, and there is no way to make sure of it
 * without sockets.
 *
 * Two path spaces:
 *   /realms/<realm>/protocol/openid-connect/token → fake Keycloak
 *   everything else                                → fake graal-api
 */
export const DEFAULT_FAKE_PORT = 7333;

async function readBody(
  req: IncomingMessage,
): Promise<{ text: string; parts: Array<{ filename: string; size: number; bytes: Uint8Array }> }> {
  const chunks: Buffer[] = [];
  for await (const chunk of req) chunks.push(chunk as Buffer);
  const buffer = Buffer.concat(chunks);
  const contentType = req.headers['content-type'] ?? '';
  if (!contentType.startsWith('multipart/form-data')) return { text: buffer.toString('utf8'), parts: [] };

  // Minimal reading of a multipart body: we only need the name and size of the parts.
  const boundary = /boundary=("?)([^";]+)\1/.exec(contentType)?.[2];
  if (!boundary) return { text: '', parts: [] };
  const parts: Array<{ filename: string; size: number; bytes: Uint8Array }> = [];
  for (const chunk of buffer.toString('latin1').split(`--${boundary}`)) {
    const filename = /filename="([^"]*)"/.exec(chunk)?.[1];
    if (!filename) continue;
    const separator = chunk.indexOf('\r\n\r\n');
    if (separator < 0) continue;
    const content = chunk.slice(separator + 4).replace(/\r\n$/, '');
    const bytes = new Uint8Array(Buffer.from(content, 'latin1'));
    parts.push({ filename, size: bytes.length, bytes });
  }
  return { text: '', parts };
}

export type FakeApiHandle = {
  server: Server;
  url: string;
  port: number;
  /**
   * Requests received since startup, token included. Used to prove that a request refused
   * by the MCP server (foreign Host, body too big) NEVER reached the API.
   */
  requests: () => number;
  close: () => Promise<void>;
};

/**
 * Public lookup of a tenant (`GET /tenants/<id>?attribute=realm`, without token): it is what the
 * MCP queries for the tenants that `GRAAL_MCP_TENANTS` does not name. The tests set tenants there,
 * simulate an outage (`down`) and count the calls (`lookups`).
 */
export const fakeDirectory = {
  realms: new Map<string, string>(),
  down: false,
  lookups: 0,
  /** Keycloak RFC 8414 metadata: simulated outage, and counted calls. */
  kcDown: false,
  kcFetches: 0,
  reset() {
    this.realms.clear();
    this.down = false;
    this.lookups = 0;
    this.kcDown = false;
    this.kcFetches = 0;
  },
};

export function startFakeApi(requestedPort = DEFAULT_FAKE_PORT, host = '127.0.0.1'): Promise<FakeApiHandle> {
  // The port is only known after `listen` when asking for 0 (free port assigned by the system):
  // the `iss` of the tokens must carry the real port, otherwise the realm guard rejects everything.
  let port = requestedPort;
  let requests = 0;
  const server = createServer((req, res) => {
    requests += 1;
    void respond(req, res).catch(() => {
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end('{"code":"fake_api_error"}');
    });
  });

  async function respond(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const url = new URL(req.url ?? '/', `http://${req.headers.host ?? 'localhost'}`);
    const { text, parts } = await readBody(req);
    const issuer = `http://${host}:${port}`;

    const token = /^\/realms\/([^/]+)\/protocol\/openid-connect\/token$/.exec(url.pathname);
    if (token?.[1]) {
      const result = handleToken(issuer, decodeURIComponent(token[1]), new URLSearchParams(text));
      send(res, result.status, result.headers, result.body);
      return;
    }

    const kcMeta = /^\/\.well-known\/oauth-authorization-server\/realms\/([^/]+)$/.exec(url.pathname);
    if (kcMeta?.[1]) {
      fakeDirectory.kcFetches += 1;
      const realm = decodeURIComponent(kcMeta[1]);
      const base = `${issuer}/realms/${encodeURIComponent(realm)}`;
      if (fakeDirectory.kcDown) send(res, 503, {}, { error: 'down' });
      else if (realm === 'unknown-kc') send(res, 404, {}, { error: 'Realm does not exist' });
      else
        send(
          res,
          200,
          {},
          {
            issuer: base,
            authorization_endpoint: `${base}/protocol/openid-connect/auth`,
            token_endpoint: `${base}/protocol/openid-connect/token`,
            registration_endpoint: `${base}/clients-registrations/openid-connect`,
            code_challenge_methods_supported: ['S256'],
            authorization_response_iss_parameter_supported: true,
          },
        );
      return;
    }

    const directory = /^\/tenants\/([^/]+)$/.exec(url.pathname);
    if (directory?.[1] && url.searchParams.get('attribute') === 'realm') {
      fakeDirectory.lookups += 1;
      const id = decodeURIComponent(directory[1]);
      const realm = fakeDirectory.realms.get(id);
      if (fakeDirectory.down) send(res, 503, {}, { code: 'unavailable' });
      else if (realm === undefined) send(res, 404, {}, { code: 'NOT_FOUND' });
      else send(res, 200, {}, { id, name: id, realm });
      return;
    }

    const headers: Record<string, string> = {};
    for (const [key, value] of Object.entries(req.headers)) {
      if (typeof value === 'string') headers[key.toLowerCase()] = value;
    }
    const request: FakeRequest = {
      method: req.method ?? 'GET',
      path: url.pathname,
      query: url.searchParams,
      headers,
      body: parts.length > 0 ? parts : text ? (JSON.parse(text) as unknown) : undefined,
    };
    const result = handleApi(request);
    send(res, result.status, result.headers, result.body);
  }

  function send(res: ServerResponse, status: number, headers: Record<string, string>, body: unknown): void {
    if (body === undefined) {
      res.writeHead(status, headers);
      res.end();
      return;
    }
    if (body instanceof Uint8Array) {
      res.writeHead(status, headers);
      res.end(Buffer.from(body));
      return;
    }
    const payload = typeof body === 'string' ? body : JSON.stringify(body);
    res.writeHead(status, { 'Content-Type': 'application/json', ...headers });
    res.end(payload);
  }

  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(requestedPort, host, () => {
      const address = server.address();
      port = typeof address === 'object' && address ? address.port : requestedPort;
      resolve({
        server,
        url: `http://${host}:${port}`,
        port,
        requests: () => requests,
        close: () => new Promise<void>((done) => server.close(() => done())),
      });
    });
  });
}

// Launch direct : `pnpm -C web/apps/mcp fake-api`
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const port = Number(process.env['GRAAL_FAKE_API_PORT'] ?? DEFAULT_FAKE_PORT);
  void startFakeApi(port).then((handle) => process.stderr.write(`fake graal-api on ${handle.url}\n`));
}
