// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { MOCK_PROJECT_ID } from './db';

/**
 * MSW handlers of interactive sessions (ADR 0042 §5), like `SessionHandler`:
 *   - `GET /sessions`: bare array as `application/json` (legacy contract);
 *   - `POST /sessions?workspace_name=&infrastructure_id=&instance_type=` without body: the session,
 *     `starting`; `workspace_name` absent → 400 `SESSION_INVALID`;
 *   - `GET /sessions/{id}`: the whole session with `Accept: …session+json`, otherwise its state as a string;
 *   - `POST /sessions/{id}` (`sessioncell+json`): the simulated kernel evaluates `print(<expr>)` and `<expr>`
 *     of an arithmetic line, keeps its variables `x = <expr>` from one cell to the next, and returns a
 *     `ZeroDivisionError` for `1 / 0` — enough to show output, result and exception;
 *   - `DELETE /sessions/{id}`: JSON string. Unknown session → 404 `SESSION_NOT_FOUND`.
 * The state lives in the closure: a page reload starts again from the seed.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const SESSION = 'application/vnd.graal.systems.v1.session+json';
const RESULT = 'application/vnd.graal.systems.v1.sessionresult+json';
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

type MockSession = {
  id: string;
  tenant_id: string;
  workspace_id: string;
  project_id?: string;
  name: string;
  kernel: string;
  owner: string;
  status: string;
  created: string;
  last_time_used: string;
};

const notFound = (id: string) =>
  HttpResponse.json(
    { code: 'SESSION_NOT_FOUND', message: `Session ${id} not found` },
    { status: 404, headers: ERROR_HEADERS },
  );

/** An arithmetic line on integers and known variables — nothing else is evaluated. */
function evaluate(expression: string, variables: Map<string, number>): number | undefined {
  const tokens = expression.trim().match(/\d+|[A-Za-z_]\w*|[-+*/()]/gu);
  if (!tokens || tokens.join('').length !== expression.replace(/\s+/gu, '').length) return undefined;
  let index = 0;
  const peek = () => tokens[index];
  const atom = (): number => {
    const token = tokens[index++];
    if (token === '(') {
      const value = sum();
      index++;
      return value;
    }
    if (token && /^\d+$/u.test(token)) return Number(token);
    if (token && variables.has(token)) return variables.get(token)!;
    throw new Error(token ?? '');
  };
  const product = (): number => {
    let value = atom();
    while (peek() === '*' || peek() === '/') {
      const op = tokens[index++];
      const right = atom();
      if (op === '/' && right === 0) throw new RangeError('division by zero');
      value = op === '*' ? value * right : value / right;
    }
    return value;
  };
  const sum = (): number => {
    let value = product();
    while (peek() === '+' || peek() === '-') {
      const op = tokens[index++];
      const right = product();
      value = op === '+' ? value + right : value - right;
    }
    return value;
  };
  const value = sum();
  if (index !== tokens.length) throw new Error('syntax');
  return value;
}

export function sessionsHandlers() {
  const now = () => new Date().toISOString();
  const sessions: MockSession[] = [
    {
      id: 'ses_exploration',
      tenant_id: 'energie-demo',
      workspace_id: 'wks_kernel_exploration',
      project_id: MOCK_PROJECT_ID,
      name: 'exploration-conso',
      kernel: 'python3',
      owner: 'usr_vincent',
      status: 'running',
      created: '2026-10-10T08:00:00Z',
      last_time_used: '2026-10-10T09:30:00Z',
    },
  ];
  const variables = new Map<string, Map<string, number>>();
  let counter = 0;

  return [
    http.get(route('/sessions'), () =>
      HttpResponse.json(sessions as unknown as JsonBodyType, { headers: JSON_HEADERS }),
    ),

    http.post(route('/sessions'), ({ request }) => {
      const query = new URL(request.url).searchParams;
      const name = query.get('workspace_name');
      if (!name || !query.get('infrastructure_id')) {
        return HttpResponse.json(
          { code: 'SESSION_INVALID', message: 'workspace_name is required (at most 128 characters)' },
          { status: 400, headers: ERROR_HEADERS },
        );
      }
      counter += 1;
      const session: MockSession = {
        id: `ses_${counter.toString().padStart(4, '0')}`,
        tenant_id: request.headers.get('X-Tenant') ?? 'energie-demo',
        workspace_id: `wks_kernel_${counter}`,
        ...(query.get('project_id') ? { project_id: query.get('project_id')! } : {}),
        name,
        kernel: query.get('kernel') ?? 'python3',
        owner: 'usr_vincent',
        // The kernel "starts": it is ready at the first read that follows.
        status: 'starting',
        created: now(),
        last_time_used: now(),
      };
      sessions.push(session);
      return HttpResponse.json(session, { headers: { 'Content-Type': SESSION } });
    }),

    http.get(route('/sessions/:sessionId'), ({ params, request }) => {
      const session = sessions.find((item) => item.id === params['sessionId']);
      if (!session) return notFound(String(params['sessionId']));
      const whole = (request.headers.get('Accept') ?? '').includes('session+json');
      const answer = whole
        ? HttpResponse.json({ ...session }, { headers: { 'Content-Type': SESSION } })
        : HttpResponse.json(session.status, { headers: JSON_HEADERS });
      if (session.status === 'starting') session.status = 'running';
      return answer;
    }),

    http.post(route('/sessions/:sessionId'), async ({ params, request }) => {
      const session = sessions.find((item) => item.id === params['sessionId']);
      if (!session) return notFound(String(params['sessionId']));
      const body = (await request.json().catch(() => ({}))) as { code?: string };
      const code = body.code ?? '';
      const scope = variables.get(session.id) ?? new Map<string, number>();
      variables.set(session.id, scope);
      const outputs: unknown[] = [];
      let status = 'ok';
      try {
        for (const line of code
          .split('\n')
          .map((item) => item.trim())
          .filter(Boolean)) {
          const assign = /^([A-Za-z_]\w*)\s*=\s*(.+)$/u.exec(line);
          const printed = /^print\((.+)\)$/u.exec(line);
          if (assign) scope.set(assign[1]!, evaluate(assign[2]!, scope) ?? 0);
          else if (printed)
            outputs.push({
              output_type: 'stream',
              name: 'stdout',
              text: `${evaluate(printed[1]!, scope)}\n`,
            });
          else
            outputs.push({
              output_type: 'execute_result',
              data: { 'text/plain': String(evaluate(line, scope)) },
            });
        }
      } catch (error) {
        status = 'error';
        const zero = error instanceof RangeError;
        outputs.push({
          output_type: 'error',
          ename: zero ? 'ZeroDivisionError' : 'NameError',
          evalue: zero ? 'division by zero' : `name '${(error as Error).message}' is not defined`,
          traceback: [
            zero ? 'ZeroDivisionError: division by zero' : `NameError: ${(error as Error).message}`,
          ],
        });
      }
      counter += 1;
      session.last_time_used = now();
      return HttpResponse.json(
        { status, execution_count: counter, outputs, duration_ms: 3 } as JsonBodyType,
        { headers: { 'Content-Type': RESULT } },
      );
    }),

    http.delete(route('/sessions/:sessionId'), ({ params }) => {
      const index = sessions.findIndex((item) => item.id === params['sessionId']);
      if (index < 0) return notFound(String(params['sessionId']));
      sessions.splice(index, 1);
      return HttpResponse.json(`Session ${String(params['sessionId'])} has been deleted.`, {
        headers: JSON_HEADERS,
      });
    }),
  ];
}
