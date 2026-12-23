// SPDX-License-Identifier: Apache-2.0
import { AsyncLocalStorage } from 'node:async_hooks';
import { randomBytes } from 'node:crypto';
import { createServer as createHttpServer, type Server } from 'node:http';

/**
 * Telemetry of tool calls, without dependencies (no prom-client, no OpenTelemetry SDK).
 *
 * Three signals, and one rule that holds them all: **neither a tool's arguments nor its result
 * come out**. An argument can carry a table name, SQL, a bucket path; a result,
 * business data. The log and the metrics only know the tool NAME (a closed
 * list: bounded cardinality), its duration, its outcome, the session's tenant and the trace identifier.
 *
 * 1. **Log**: one JSON line per call, on **stderr** — stdout belongs to JSON-RPC in stdio.
 * 2. **Metrics**: `graal_mcp_tool_calls_total{tool,outcome}` and
 *    `graal_mcp_tool_duration_seconds{tool}`, in the Prometheus text exposition format, served by
 *    a SEPARATE listener (`GRAAL_MCP_METRICS_PORT`): the MCP ingress routes the whole of `/` to the main
 *    port, metrics there would be public.
 * 3. **Trace**: one W3C `traceparent` per tool call, the same on all the requests the tool
 *    makes to graal-api (`GraalApiClient.#headers` reads it from the asynchronous context of the call).
 *    If the incoming MCP request carries a VALID W3C `traceparent` (HTTP header), that one is
 *    reused and propagated as is (`parseTraceparent`): the tool call joins the caller's
 *    trace. Absent or invalid, a fresh `traceparent` is drawn, as before.
 */

export type ToolOutcome = 'ok' | 'tool_error' | 'exception';

export type TraceContext = {
  /** 32 hexadecimal characters, never all zeros (W3C Trace Context §3.2.2.3). */
  traceId: string;
  /** 16 hexadecimal characters, never all zeros. */
  spanId: string;
  sampled: boolean;
  /**
   * The flags (2 hexadecimals) of an INCOMING `traceparent`, reused as is: the bits this
   * server does not know are propagated (W3C §3.3). Absent from a trace drawn here (`sampled` decides).
   */
  flags?: string;
};

/** Default of `GRAAL_MCP_TRACE_SAMPLE_RATIO`: one call in ten is marked "sampled". */
export const DEFAULT_TRACE_SAMPLE_RATIO = 0.1;

const nonZeroHex = (bytes: number): string => {
  for (;;) {
    const value = randomBytes(bytes).toString('hex');
    if (/[^0]/.test(value)) return value;
  }
};

/** New trace context for ONE tool call. `random` is injectable for the tests. */
export function newTraceContext(sampleRatio: number, random: () => number = Math.random): TraceContext {
  return { traceId: nonZeroHex(16), spanId: nonZeroHex(8), sampled: random() < sampleRatio };
}

/** `00-<traceId>-<spanId>-<flags>` (version 00, flag `01` = sampled). */
export function formatTraceparent(trace: TraceContext): string {
  return `00-${trace.traceId}-${trace.spanId}-${trace.flags ?? (trace.sampled ? '01' : '00')}`;
}

const TRACEPARENT = /^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(-.*)?$/;

/**
 * Reads the `traceparent` header of an incoming MCP request (W3C Trace Context §3.2), or `undefined` if it
 * is absent or invalid — the call then goes out with a fresh trace, as without a header.
 *
 * Strict, because a value chosen by the caller ends up in outgoing headers and logs:
 * LOWERCASE hexadecimal, `trace-id` and `parent-id` never all zeros, version `ff` forbidden, version
 * `00` without extra field; a higher version is read on its first four fields (§3.2.4) and
 * sent back as version `00`. A repeated header (Node joins them with a comma) is not a valid
 * value: it is refused.
 */
export function parseTraceparent(header: string | undefined): TraceContext | undefined {
  if (header === undefined) return undefined;
  const match = TRACEPARENT.exec(header.trim());
  if (!match) return undefined;
  const [, version, traceId, spanId, flags, rest] = match as unknown as [
    string,
    string,
    string,
    string,
    string,
    string | undefined,
  ];
  if (version === 'ff') return undefined;
  if (version === '00' && rest !== undefined) return undefined;
  if (!/[^0]/.test(traceId) || !/[^0]/.test(spanId)) return undefined;
  return { traceId, spanId, sampled: (Number.parseInt(flags, 16) & 1) === 1, flags };
}

const storage = new AsyncLocalStorage<TraceContext>();

/** Runs `fn` in the call's trace context: every request made beneath carries it. */
export function runWithTrace<T>(trace: TraceContext, fn: () => Promise<T>): Promise<T> {
  return storage.run(trace, fn);
}

/** `traceparent` of the current tool call, or `undefined` outside a call. */
export function currentTraceparent(): string | undefined {
  const trace = storage.getStore();
  return trace ? formatTraceparent(trace) : undefined;
}

/** Histogram buckets, in seconds: from a quick read to a tool that waits for a run. */
export const DURATION_BUCKETS = [0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60] as const;

type Histogram = { buckets: number[]; sum: number; count: number };

/** Escaping of a label value (text exposition format: `\`, `"`, newline). */
const escapeLabel = (value: string) =>
  value.replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\n/g, '\\n');

/** In-memory registry of the two tool metrics. One instance per process is enough. */
export class ToolMetrics {
  readonly #calls = new Map<string, Map<ToolOutcome, number>>();
  readonly #durations = new Map<string, Histogram>();

  observe(tool: string, outcome: ToolOutcome, seconds: number): void {
    const byOutcome = this.#calls.get(tool) ?? new Map<ToolOutcome, number>();
    byOutcome.set(outcome, (byOutcome.get(outcome) ?? 0) + 1);
    this.#calls.set(tool, byOutcome);

    const histogram = this.#durations.get(tool) ?? {
      buckets: DURATION_BUCKETS.map(() => 0),
      sum: 0,
      count: 0,
    };
    DURATION_BUCKETS.forEach((bound, index) => {
      if (seconds <= bound) histogram.buckets[index] = (histogram.buckets[index] ?? 0) + 1;
    });
    histogram.sum += seconds;
    histogram.count += 1;
    this.#durations.set(tool, histogram);
  }

  /** Prometheus text exposition format (0.0.4), ended by a newline. */
  render(): string {
    const lines: string[] = [
      '# HELP graal_mcp_tool_calls_total MCP tool calls, by tool and outcome.',
      '# TYPE graal_mcp_tool_calls_total counter',
    ];
    for (const [tool, byOutcome] of [...this.#calls].sort(([a], [b]) => a.localeCompare(b))) {
      for (const [outcome, count] of [...byOutcome].sort(([a], [b]) => a.localeCompare(b))) {
        lines.push(`graal_mcp_tool_calls_total{tool="${escapeLabel(tool)}",outcome="${outcome}"} ${count}`);
      }
    }
    lines.push(
      '# HELP graal_mcp_tool_duration_seconds Duration of an MCP tool call, in seconds.',
      '# TYPE graal_mcp_tool_duration_seconds histogram',
    );
    for (const [tool, histogram] of [...this.#durations].sort(([a], [b]) => a.localeCompare(b))) {
      const label = `tool="${escapeLabel(tool)}"`;
      DURATION_BUCKETS.forEach((bound, index) => {
        lines.push(
          `graal_mcp_tool_duration_seconds_bucket{${label},le="${bound}"} ${histogram.buckets[index] ?? 0}`,
        );
      });
      lines.push(
        `graal_mcp_tool_duration_seconds_bucket{${label},le="+Inf"} ${histogram.count}`,
        `graal_mcp_tool_duration_seconds_sum{${label}} ${histogram.sum}`,
        `graal_mcp_tool_duration_seconds_count{${label}} ${histogram.count}`,
      );
    }
    return `${lines.join('\n')}\n`;
  }
}

/** The process registry: shared by all sessions (one session per request in HTTP). */
export const toolMetrics = new ToolMetrics();

export type ToolCallLog = {
  tool: string;
  readOnly: boolean;
  durationMs: number;
  outcome: ToolOutcome;
  tenant: string;
  traceId: string;
};

/**
 * One JSON line on stderr. The keys are built HERE, one by one: nothing from an argument or
 * a result can slip in through an object spread.
 */
export function logToolCall(entry: ToolCallLog): void {
  const line: ToolCallLog = {
    tool: entry.tool,
    readOnly: entry.readOnly,
    durationMs: entry.durationMs,
    outcome: entry.outcome,
    tenant: entry.tenant,
    traceId: entry.traceId,
  };
  process.stderr.write(`${JSON.stringify(line)}\n`);
}

/**
 * Wraps ONE tool call: trace context, timing, log line, metrics.
 * `outcome`: `ok`, `tool_error` (the tool returned a readable error, `isError: true`) or
 * `exception` (nothing was returned: the error goes up to the MCP SDK).
 */
export async function instrumentToolCall<T extends { isError: boolean }>(
  meta: {
    tool: string;
    readOnly: boolean;
    tenant: string;
    sampleRatio: number;
    /** The trace of the incoming `traceparent` of the MCP request (`parseTraceparent`): reused as is. */
    inbound?: TraceContext | undefined;
  },
  run: () => Promise<T>,
  metrics: ToolMetrics = toolMetrics,
): Promise<T> {
  const trace = meta.inbound ?? newTraceContext(meta.sampleRatio);
  const started = performance.now();
  let outcome: ToolOutcome = 'exception';
  try {
    const result = await runWithTrace(trace, run);
    outcome = result.isError ? 'tool_error' : 'ok';
    return result;
  } finally {
    const elapsed = performance.now() - started;
    metrics.observe(meta.tool, outcome, elapsed / 1000);
    logToolCall({
      tool: meta.tool,
      readOnly: meta.readOnly,
      durationMs: Math.round(elapsed),
      outcome,
      tenant: meta.tenant,
      traceId: trace.traceId,
    });
  }
}

export type MetricsServerHandle = { server: Server; port: number; close: () => Promise<void> };

/**
 * Metrics listener: `GET /metrics` and nothing else (404). No Host/Origin guard: it only
 * serves counters (tool names, durations), and it is not behind the ingress — the MCP
 * Service only publishes the main port; only a pod scrape reaches it.
 */
export async function startMetricsServer(
  port: number,
  host: string,
  metrics: ToolMetrics = toolMetrics,
): Promise<MetricsServerHandle> {
  const server = createHttpServer((req, res) => {
    const path = new URL(req.url ?? '/', 'http://graal-mcp-metrics.invalid').pathname;
    if (path === '/metrics' && (req.method === 'GET' || req.method === 'HEAD')) {
      const body = metrics.render();
      res.writeHead(200, {
        'Content-Type': 'text/plain; version=0.0.4; charset=utf-8',
        'Content-Length': Buffer.byteLength(body),
      });
      res.end(req.method === 'HEAD' ? undefined : body);
      return;
    }
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Metrics: GET /metrics.\n');
  });
  await new Promise<void>((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, host, resolve);
  });
  const address = server.address();
  return {
    server,
    port: typeof address === 'object' && address ? address.port : port,
    close: () => new Promise<void>((resolve) => server.close(() => resolve())),
  };
}
