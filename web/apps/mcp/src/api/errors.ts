// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { AuthError } from '../auth/token.ts';
import { ConfigError, UnknownTenantError } from '../config.ts';

/**
 * Traduction d'une erreur en réponse d'outil MCP.
 *
 * Principe : **les erreurs du contrat remontent telles quelles**. Un `501 feature_disabled` n'est
 * pas une panne — c'est la réponse normale d'une fonction coupée par le périmètre v1 (règle 2 du
 * `CLAUDE.md` : jamais 404). L'agent appelant doit pouvoir le distinguer d'un incident, donc la
 * charge utile porte `kind`, `status`, `code` et une explication en clair.
 */

export type ToolErrorKind =
  | 'feature_disabled'
  | 'unauthorized'
  | 'forbidden'
  | 'not_found'
  | 'api_error'
  | 'auth_error'
  | 'config_error'
  | 'unknown_tenant'
  | 'out_of_scope'
  | 'precondition_failed'
  | 'unavailable'
  | 'rate_limited'
  | 'query_refused'
  | 'query_failed'
  | 'transport_error'
  // Gouvernance des agents, appliquée par graal-api (ADR 0080 §6) : refus nommés de la politique.
  | 'agent_revoked'
  | 'agent_not_allowed'
  | 'agent_outside_hours'
  | 'agent_rate_limited'
  // Garde-fous de CALCUL de la politique, au lancement d'un run : type, coût, capacité.
  | 'agent_compute_not_allowed'
  | 'agent_cost_limit'
  | 'agent_capacity_limit'
  | 'approval_pending'
  | 'approval_rejected'
  | 'approval_invalid'
  // Passerelle LLM (ADR 0080 §2) : budget de jetons du projet épuisé.
  | 'llm_quota_exceeded';

export type ToolErrorPayload = {
  error: true;
  kind: ToolErrorKind;
  message: string;
  status?: number;
  code?: string;
  hint?: string;
  /** `Retry-After` de la réponse (503/504, 429), en secondes : l’agent peut réessayer passé ce délai. */
  retry_after_seconds?: number;
  /** Refus d'un rejeu (`APPROVAL_PENDING`…) : la validation en cause. */
  approval_id?: string;
  details?: unknown;
};

/** Refus local : l'agent sort du périmètre que sa configuration lui accorde. */
export class OutOfScopeError extends Error {
  readonly hint: string;
  constructor(message: string, hint: string) {
    super(message);
    this.name = 'OutOfScopeError';
    this.hint = hint;
  }
}

/**
 * Refus local : il manque à l'installation quelque chose que l'outil ne peut pas inventer
 * (une identité, un type d'instance). Le geste pour y remédier est humain, d'où `hint`.
 */
export class PreconditionError extends Error {
  readonly hint: string;
  constructor(message: string, hint: string) {
    super(message);
    this.name = 'PreconditionError';
    this.hint = hint;
  }
}

/** Les codes de `queryDataWarehouse` (graal-api, `system.StandardErrorCodes`) et ce qu'ils disent à l'agent. */
const QUERY_ERRORS: Record<string, { kind: ToolErrorKind; hint: string }> = {
  DATAWAREHOUSE_QUERY_INVALID: {
    kind: 'query_refused',
    hint: 'Une seule instruction de lecture (SELECT, WITH, SHOW, DESCRIBE, EXPLAIN) : réécrire la requête.',
  },
  DATAWAREHOUSE_QUERY_FORBIDDEN: {
    kind: 'query_refused',
    hint: "La requête lit hors de l'entrepôt (autre schéma, autre catalogue, autre locataire) : ne lire que les tables que `SHOW TABLES` donne. Ne pas réessayer tel quel.",
  },
  DATAWAREHOUSE_QUERY_FAILED: {
    kind: 'query_failed',
    hint: 'Le moteur a refusé la requête (syntaxe, colonne ou table inconnue) : lire `message`, corriger, réessayer.',
  },
  DATAWAREHOUSE_QUERY_TIMEOUT: {
    kind: 'query_failed',
    hint: 'La requête a dépassé le temps alloué : la restreindre (WHERE, LIMIT, moins de colonnes) avant de réessayer.',
  },
};

/**
 * Les refus de la gouvernance des agents (graal-api, `AgentGovernanceManager`, ADR 0080 §6) et du
 * budget de la passerelle. Chacun dit à l'agent un geste différent : s'arrêter (révoqué, rejeté),
 * changer de voie (hors politique), attendre (heures, débit, validation en attente), redemander une
 * validation (empreinte différente, déjà consommée, expirée).
 */
const GOVERNANCE_ERRORS: Record<string, { kind: ToolErrorKind; hint: string }> = {
  AGENT_REVOKED: {
    kind: 'agent_revoked',
    hint: "Cet agent a été révoqué par un humain : s'arrêter, ne rien réessayer, le dire à l'utilisateur.",
  },
  AGENT_OPERATION_NOT_ALLOWED: {
    kind: 'agent_not_allowed',
    hint: "La politique de l'agent ne permet pas cette opération : ne pas réessayer, choisir une autre voie ou demander à un humain d'élargir la politique.",
  },
  AGENT_PROJECT_NOT_ALLOWED: {
    kind: 'agent_not_allowed',
    hint: "La politique de l'agent ne permet pas ce projet : rester dans les projets permis.",
  },
  AGENT_OUTSIDE_HOURS: {
    kind: 'agent_outside_hours',
    hint: "Hors des heures d'activité de l'agent (UTC) : ne pas réessayer avant la prochaine plage permise.",
  },
  AGENT_RATE_LIMITED: {
    kind: 'agent_rate_limited',
    hint: "Plafond horaire de requêtes de l'agent atteint : attendre Retry-After, ne pas enchaîner les appels.",
  },
  // Garde-fous de calcul de la politique (graal-api, `AgentComputeManager`), jugés au lancement d'un run : le message
  // de l'API nomme la borne ET la liste permise ; l'agent choisit un autre type, une autre taille, ou s'arrête.
  AGENT_JOB_TYPE_NOT_ALLOWED: {
    kind: 'agent_compute_not_allowed',
    hint: "La politique de l'agent ne permet pas ce type de job (le message liste les types permis) : choisir un type permis, ne pas réessayer tel quel.",
  },
  AGENT_INSTANCE_TYPE_NOT_ALLOWED: {
    kind: 'agent_compute_not_allowed',
    hint: "La politique de l'agent ne permet pas ce type d'instance (le message liste ceux qui le sont) : relancer avec un `instance_type` permis (list_instance_types), ou demander à un humain d'élargir la politique.",
  },
  AGENT_RUN_DURATION_UNENFORCEABLE: {
    kind: 'agent_compute_not_allowed',
    hint: "La politique plafonne la durée d'un run, et un job continu n'a pas d'échéance à plafonner : lancer un job non continu.",
  },
  AGENT_RUN_COST_EXCEEDED: {
    kind: 'agent_cost_limit',
    hint: "La dépense maximale estimée de ce run (prix × échéance) dépasse le plafond de la politique : prendre un type d'instance plus petit, ou un job à échéance plus courte, ou demander à un humain de relever le plafond.",
  },
  AGENT_RUN_COST_UNBOUNDED: {
    kind: 'agent_cost_limit',
    hint: "La politique plafonne le coût d'un run, et ce run n'a pas d'échéance qui le borne : lancer un job non continu, avec une échéance (timeout_seconds).",
  },
  AGENT_RUN_COST_UNKNOWN: {
    kind: 'agent_cost_limit',
    hint: "La politique plafonne le coût, et la grille des prix n'a pas de prix pour ce type d'instance : choisir un type tarifé, ou demander à un humain de tarifer celui-ci. Ne pas réessayer tel quel.",
  },
  AGENT_CONCURRENT_RUNS_EXCEEDED: {
    kind: 'agent_capacity_limit',
    hint: "Trop de runs de cet agent sont déjà en cours (plafond de la politique) : attendre qu'un run se termine (list_runs), puis relancer ; ne pas lancer en rafale.",
  },
  AGENT_DAILY_COST_EXCEEDED: {
    kind: 'agent_capacity_limit',
    hint: 'Le plafond de dépense estimée des dernières 24 h est atteint : ne pas relancer avant Retry-After (les runs sortent de la fenêtre), ou demander à un humain de relever le plafond.',
  },
  APPROVAL_PENDING: {
    kind: 'approval_pending',
    hint: "La validation n'est pas encore donnée : suivre get_approval_status, puis rejouer avec le même approval_id une fois « approved ».",
  },
  APPROVAL_REJECTED: {
    kind: 'approval_rejected',
    hint: "Un humain a rejeté l'action : ne pas la rejouer, le dire à l'utilisateur.",
  },
  APPROVAL_MISMATCH: {
    kind: 'approval_invalid',
    hint: "La requête rejouée n'est pas celle qui a été validée : rejouer avec EXACTEMENT les mêmes arguments, ou rappeler l'outil sans approval_id pour une nouvelle demande.",
  },
  APPROVAL_ALREADY_USED: {
    kind: 'approval_invalid',
    hint: "Cette validation a déjà servi (elle vaut une fois) : rappeler l'outil sans approval_id pour une nouvelle demande.",
  },
  APPROVAL_EXPIRED: {
    kind: 'approval_invalid',
    hint: "La validation a expiré : rappeler l'outil sans approval_id pour une nouvelle demande.",
  },
  APPROVAL_NOT_FOUND: {
    kind: 'approval_invalid',
    hint: "Validation inconnue (ou d'un autre agent) : rappeler l'outil sans approval_id pour une nouvelle demande.",
  },
  llm_quota_exceeded: {
    kind: 'llm_quota_exceeded',
    hint: 'Le budget de jetons du projet est épuisé : ne pas réessayer avant Retry-After ; un administrateur peut relever le budget (/llm/budgets).',
  },
};

/** Les codes de gouvernance (et de budget LLM) que `toToolErrorPayload` nomme. */
export const GOVERNANCE_CODES = Object.keys(GOVERNANCE_ERRORS);

type ErrorBody = { message?: string; reason?: string; hint?: string; code?: string };

/**
 * Corps d'erreur, au format graal (`{code, message}`) ou OpenAI (`{error: {message, type, code}}`,
 * celui de `/llm/v1/**`) : les deux sont ramenés à la même forme.
 */
function errorBody(body: unknown): ErrorBody {
  if (typeof body !== 'object' || body === null) return {};
  const inner = (body as { error?: unknown }).error;
  if (typeof inner === 'object' && inner !== null) {
    const openAi = inner as { message?: unknown; code?: unknown };
    return {
      ...(typeof openAi.message === 'string' ? { message: openAi.message } : {}),
      ...(typeof openAi.code === 'string' ? { code: openAi.code } : {}),
    };
  }
  return body as ErrorBody;
}

/** Le code d'une erreur d'API, à plat (graal) ou imbriqué (OpenAI). */
export function errorCode(error: ApiError): string | undefined {
  return error.code ?? errorBody(error.body).code;
}

/**
 * Une écriture d'agent soumise à validation humaine : graal-api a répondu **202**
 * `{code: "approval_required", approval_id, status: "pending", approval_url, replay_header}` et
 * N'A RIEN EXÉCUTÉ. Ce n'est pas une panne : l'outil rend un résultat `pending_approval`
 * (`pendingApproval`), l'agent attend la décision puis rejoue avec `approval_id`.
 */
export class ApprovalRequiredError extends Error {
  readonly approvalId: string;
  readonly approvalUrl: string | undefined;
  readonly replayHeader: string;
  readonly method: string;
  readonly path: string;
  constructor(body: Record<string, unknown>, method: string, path: string) {
    super(typeof body['message'] === 'string' ? body['message'] : 'A human must approve this action.');
    this.name = 'ApprovalRequiredError';
    this.approvalId = String(body['approval_id'] ?? '');
    this.approvalUrl = typeof body['approval_url'] === 'string' ? body['approval_url'] : undefined;
    this.replayHeader =
      typeof body['replay_header'] === 'string' ? body['replay_header'] : 'X-Graal-Approval';
    this.method = method;
    this.path = path;
  }
}

/** Le corps d'un 202 est-il celui de la gouvernance (et pas un 202 métier, ex. démarrer un espace) ? */
export function isApprovalRequired(body: unknown): body is Record<string, unknown> {
  return (
    typeof body === 'object' &&
    body !== null &&
    (body as { code?: unknown }).code === 'approval_required' &&
    typeof (body as { approval_id?: unknown }).approval_id === 'string'
  );
}

export type PendingApproval = {
  status: 'pending_approval';
  pending_approval: true;
  tool: string;
  approval_id: string;
  approval_url?: string;
  replay_header: string;
  operation: string;
  message: string;
  next_steps: string;
};

/** Résultat structuré (pas une erreur) d'un outil dont l'action attend une validation humaine. */
export function pendingApproval(
  tool: string,
  error: ApprovalRequiredError,
  replayable: boolean,
): PendingApproval {
  return {
    status: 'pending_approval',
    pending_approval: true,
    tool,
    approval_id: error.approvalId,
    ...(error.approvalUrl ? { approval_url: error.approvalUrl } : {}),
    replay_header: error.replayHeader,
    operation: `${error.method} ${error.path}`,
    message: `${error.message} — rien n'a été exécuté.`,
    next_steps: replayable
      ? `Un humain ré-authentifié doit valider la demande (console, écran « Validations »). Suivre get_approval_status avec approval_id=${error.approvalId}, puis rappeler ${tool} avec EXACTEMENT les mêmes arguments et approval_id=${error.approvalId} : la requête passe une fois.`
      : `Un humain doit valider cette lecture (console, écran « Validations ») ; cet outil ne sait pas la rejouer : le dire à l'utilisateur.`,
  };
}

export function toToolErrorPayload(error: unknown): ToolErrorPayload {
  if (error instanceof ApiError) {
    const body = errorBody(error.body);
    if (error.isFeatureDisabled) {
      return {
        error: true,
        kind: 'feature_disabled',
        status: 501,
        code: 'feature_disabled',
        message:
          body.message ??
          "Cette fonction est désactivée sur cette installation (périmètre v1). Ce n'est pas une panne : le contrat REST reste stable et répond 501 `feature_disabled`, jamais 404.",
        hint: body.hint ?? 'Ne pas réessayer : choisir une autre voie ou le dire à l’utilisateur.',
        details: error.body,
      };
    }
    // 503 `DATABASE_BUSY` / 504 `DATABASE_TIMEOUT` (pool R2DBC, 2eb44025) : l'INVERSE d'un 501.
    // La fonction existe, la base est momentanément occupée : réessayer a un sens, passé Retry-After.
    if (error.isBusy) {
      const delai = error.retryAfterSeconds;
      return {
        error: true,
        kind: 'unavailable',
        status: error.status,
        ...(error.code ? { code: error.code } : {}),
        message:
          body.message ??
          body.reason ??
          `La base de graal est momentanément ${error.status === 504 ? 'trop lente' : 'occupée'} (HTTP ${error.status}).`,
        hint:
          delai === undefined
            ? 'Réessayer dans quelques secondes, une fois ; si cela persiste, le dire à l’utilisateur.'
            : `Réessayer dans ${delai} s (Retry-After), une fois ; si cela persiste, le dire à l’utilisateur.`,
        ...(delai === undefined ? {} : { retry_after_seconds: delai }),
        details: error.body,
      };
    }
    // Gouvernance des agents et budget LLM : le code nommé l'emporte sur le statut (un 429
    // AGENT_RATE_LIMITED n'est pas une limite de débit générale, un 403 AGENT_REVOKED pas un RBAC).
    const code = errorCode(error);
    const governance = code ? GOVERNANCE_ERRORS[code] : undefined;
    if (code && governance) {
      const delai = error.retryAfterSeconds;
      const approvalId = (error.body as { approval_id?: unknown } | undefined)?.approval_id;
      return {
        error: true,
        kind: governance.kind,
        status: error.status,
        code,
        message: body.message ?? body.reason ?? `graal-api a refusé l'appel de l'agent (${code}).`,
        hint: governance.hint,
        ...(delai === undefined ? {} : { retry_after_seconds: delai }),
        ...(typeof approvalId === 'string' ? { approval_id: approvalId } : {}),
        details: error.body,
      };
    }
    // 429 : le client a déjà attendu et rejoué une fois (`api/client.ts`, dette 4). Ce qui arrive ici
    // est un second refus, ou une attente annoncée trop longue pour être faite à la place de l'agent.
    if (error.status === 429) {
      const delai = error.retryAfterSeconds;
      return {
        error: true,
        kind: 'rate_limited',
        status: 429,
        ...(error.code ? { code: error.code } : {}),
        message:
          body.message ??
          body.reason ??
          'Trop de requêtes : graal limite le débit de cet appelant (HTTP 429).',
        hint:
          delai === undefined
            ? 'Ralentir : attendre avant de réessayer, et ne pas enchaîner les appels en boucle.'
            : `Attendre ${delai} s (Retry-After) avant de réessayer ; ne pas enchaîner les appels en boucle.`,
        ...(delai === undefined ? {} : { retry_after_seconds: delai }),
        details: error.body,
      };
    }
    // Requêtes SQL (`queryDataWarehouse`, `query_sql`) : un refus de la requête n'est pas une panne,
    // et un échec du moteur non plus. Le code du contrat les distingue ; l'agent réécrit sa requête.
    const query = code ? QUERY_ERRORS[code] : undefined;
    if (query) {
      return {
        error: true,
        kind: query.kind,
        status: error.status,
        code: code!,
        message: body.message ?? body.reason ?? `La requête SQL a été refusée (HTTP ${error.status}).`,
        hint: body.hint ?? query.hint,
        details: error.body,
      };
    }
    const kind: ToolErrorKind =
      error.status === 401
        ? 'unauthorized'
        : error.status === 403
          ? 'forbidden'
          : error.status === 404
            ? 'not_found'
            : 'api_error';
    return {
      error: true,
      kind,
      status: error.status,
      ...(code ? { code } : {}),
      message: body.message ?? body.reason ?? `L'API graal a répondu HTTP ${error.status}.`,
      ...(body.hint ? { hint: body.hint } : {}),
      ...(kind === 'forbidden'
        ? { hint: body.hint ?? "Le rôle de l'agent ne couvre pas cette ressource (RBAC par projet)." }
        : {}),
      details: error.body,
    };
  }

  if (error instanceof AuthError) {
    return {
      error: true,
      kind: 'auth_error',
      ...(error.status === undefined ? {} : { status: error.status }),
      message: error.message,
      hint: "Vérifier l'Application graal du tenant (client credentials) et l'accessibilité de Keycloak.",
      ...(error.detail ? { details: error.detail } : {}),
    };
  }

  if (error instanceof UnknownTenantError) {
    return {
      error: true,
      kind: 'unknown_tenant',
      message: error.message,
      hint: 'Le tenant est fixé par la configuration du serveur, pas par un argument d’outil.',
      details: { known: error.known },
    };
  }

  if (error instanceof OutOfScopeError) {
    return { error: true, kind: 'out_of_scope', message: error.message, hint: error.hint };
  }

  if (error instanceof PreconditionError) {
    return { error: true, kind: 'precondition_failed', message: error.message, hint: error.hint };
  }

  if (error instanceof ConfigError) {
    return { error: true, kind: 'config_error', message: error.message };
  }

  return {
    error: true,
    kind: 'transport_error',
    message: error instanceof Error ? error.message : String(error),
    hint: "L'API graal est peut-être injoignable.",
  };
}
