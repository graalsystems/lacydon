// SPDX-License-Identifier: Apache-2.0
import { AsyncLocalStorage } from 'node:async_hooks';
import { randomBytes } from 'node:crypto';
import { createServer as createHttpServer, type Server } from 'node:http';

/**
 * Télémétrie des appels d'outils, sans dépendance (pas de prom-client, pas d'OpenTelemetry SDK).
 *
 * Trois signaux, et une règle qui les tient tous : **ni les arguments ni le résultat d'un outil
 * n'en sortent**. Un argument peut porter un nom de table, un SQL, un chemin de bucket ; un résultat,
 * des données métier. Le journal et les métriques ne connaissent que le NOM de l'outil (une liste
 * fermée : cardinalité bornée), sa durée, son issue, le tenant de la session et l'identifiant de trace.
 *
 * 1. **Journal** : une ligne JSON par appel, sur **stderr** — stdout appartient au JSON-RPC en stdio.
 * 2. **Métriques** : `graal_mcp_tool_calls_total{tool,outcome}` et
 *    `graal_mcp_tool_duration_seconds{tool}`, au format d'exposition texte de Prometheus, servies par
 *    un listener SÉPARÉ (`GRAAL_MCP_METRICS_PORT`) : l'ingress du MCP route `/` en entier vers le port
 *    principal, des métriques y seraient publiques.
 * 3. **Trace** : un `traceparent` W3C par appel d'outil, le même sur toutes les requêtes que l'outil
 *    fait à graal-api (`GraalApiClient.#headers` le lit dans le contexte asynchrone de l'appel). Si la
 *    requête MCP entrante porte un `traceparent` W3C VALIDE (en-tête HTTP), c'est celui-là qui est
 *    repris et propagé tel quel (`parseTraceparent`) : l'appel d'outil s'inscrit dans la trace de
 *    l'appelant. Absent ou invalide, un `traceparent` neuf est tiré, comme avant.
 */

export type ToolOutcome = 'ok' | 'tool_error' | 'exception';

export type TraceContext = {
  /** 32 caractères hexadécimaux, jamais tous nuls (W3C Trace Context §3.2.2.3). */
  traceId: string;
  /** 16 caractères hexadécimaux, jamais tous nuls. */
  spanId: string;
  sampled: boolean;
  /**
   * Les drapeaux (2 hexadécimaux) d'un `traceparent` ENTRANT, repris tels quels : les bits que ce
   * serveur ne connaît pas sont propagés (W3C §3.3). Absent d'une trace tirée ici (`sampled` décide).
   */
  flags?: string;
};

/** Défaut de `GRAAL_MCP_TRACE_SAMPLE_RATIO` : un appel sur dix est marqué « échantillonné ». */
export const DEFAULT_TRACE_SAMPLE_RATIO = 0.1;

const nonZeroHex = (bytes: number): string => {
  for (;;) {
    const value = randomBytes(bytes).toString('hex');
    if (/[^0]/.test(value)) return value;
  }
};

/** Nouveau contexte de trace pour UN appel d'outil. `random` est injectable pour les tests. */
export function newTraceContext(sampleRatio: number, random: () => number = Math.random): TraceContext {
  return { traceId: nonZeroHex(16), spanId: nonZeroHex(8), sampled: random() < sampleRatio };
}

/** `00-<traceId>-<spanId>-<flags>` (version 00, drapeau `01` = échantillonné). */
export function formatTraceparent(trace: TraceContext): string {
  return `00-${trace.traceId}-${trace.spanId}-${trace.flags ?? (trace.sampled ? '01' : '00')}`;
}

const TRACEPARENT = /^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(-.*)?$/;

/**
 * Lit l'en-tête `traceparent` d'une requête MCP entrante (W3C Trace Context §3.2), ou `undefined` s'il
 * est absent ou invalide — l'appel part alors avec une trace neuve, comme sans en-tête.
 *
 * Strict, parce qu'une valeur choisie par l'appelant finit dans les en-têtes sortants et les journaux :
 * hexadécimal MINUSCULE, `trace-id` et `parent-id` jamais tous nuls, version `ff` interdite, version
 * `00` sans champ en plus ; une version supérieure est lue sur ses quatre premiers champs (§3.2.4) et
 * renvoyée en version `00`. Un en-tête répété (Node les joint par une virgule) n'est pas une valeur
 * valide : il est refusé.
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

/** Exécute `fn` dans le contexte de trace de l'appel : toute requête faite dessous le porte. */
export function runWithTrace<T>(trace: TraceContext, fn: () => Promise<T>): Promise<T> {
  return storage.run(trace, fn);
}

/** `traceparent` de l'appel d'outil en cours, ou `undefined` hors d'un appel. */
export function currentTraceparent(): string | undefined {
  const trace = storage.getStore();
  return trace ? formatTraceparent(trace) : undefined;
}

/** Bornes de l'histogramme, en secondes : d'une lecture rapide à un outil qui attend un run. */
export const DURATION_BUCKETS = [0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60] as const;

type Histogram = { buckets: number[]; sum: number; count: number };

/** Échappement d'une valeur d'étiquette (format d'exposition texte : `\`, `"`, saut de ligne). */
const escapeLabel = (value: string) =>
  value.replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\n/g, '\\n');

/** Registre en mémoire des deux métriques d'outils. Une instance par processus suffit. */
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

  /** Format d'exposition texte de Prometheus (0.0.4), terminé par un saut de ligne. */
  render(): string {
    const lines: string[] = [
      "# HELP graal_mcp_tool_calls_total Appels d'outils MCP, par outil et par issue.",
      '# TYPE graal_mcp_tool_calls_total counter',
    ];
    for (const [tool, byOutcome] of [...this.#calls].sort(([a], [b]) => a.localeCompare(b))) {
      for (const [outcome, count] of [...byOutcome].sort(([a], [b]) => a.localeCompare(b))) {
        lines.push(`graal_mcp_tool_calls_total{tool="${escapeLabel(tool)}",outcome="${outcome}"} ${count}`);
      }
    }
    lines.push(
      "# HELP graal_mcp_tool_duration_seconds Durée d'un appel d'outil MCP, en secondes.",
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

/** Le registre du processus : partagé par toutes les sessions (une session par requête en HTTP). */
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
 * Une ligne JSON sur stderr. Les clés sont construites ICI, une par une : rien d'un argument ni
 * d'un résultat ne peut s'y glisser par un étalement d'objet.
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
 * Enveloppe UN appel d'outil : contexte de trace, chronométrage, ligne de journal, métriques.
 * `outcome` : `ok`, `tool_error` (l'outil a rendu une erreur lisible, `isError: true`) ou
 * `exception` (rien n'a été rendu : l'erreur remonte au SDK MCP).
 */
export async function instrumentToolCall<T extends { isError: boolean }>(
  meta: {
    tool: string;
    readOnly: boolean;
    tenant: string;
    sampleRatio: number;
    /** La trace du `traceparent` entrant de la requête MCP (`parseTraceparent`) : reprise telle quelle. */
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
 * Listener des métriques : `GET /metrics` et rien d'autre (404). Aucune garde Host/Origin : il ne
 * sert que des compteurs (noms d'outils, durées), et il n'est pas derrière l'ingress — le Service
 * du MCP ne publie que le port principal ; seul un scrape de pod l'atteint.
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
    res.end('Métriques : GET /metrics.\n');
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
