// SPDX-License-Identifier: Apache-2.0
/**
 * Safety net applied to **every** tool output, success or error (`src/server.ts`):
 * no secret value, no token, no S3 key goes out to the language model.
 *
 * The tools already project their outputs (`list_secrets` returns only names, a data warehouse
 * loses its password); this net covers what a projection would forget or what a backend would
 * add tomorrow. The names come from the contract (`merged.yaml`, properties of the schemas
 * `S3Uri`, `KubernetesTarget`, `DataWarehouse`, `User`, `Identity`, `Secret`…).
 *
 * `key` is **not** one of them: it is the key of a library (`code_key`), of a quota or of a
 * metric, which agents must be able to read.
 */
const SECRET_KEYS = new Set([
  'password',
  'passwd',
  'secret',
  'client_secret',
  'secret_key',
  'secret_access_key',
  'access_key',
  'access_key_id',
  'access_secret',
  'remote_application_secret',
  'service_account_credentials',
  'credentials',
  'credential',
  'bind_credential',
  'kubeconfig',
  'device_certificate',
  'private_key',
  'private_key_pem',
  // An unrolled kubeconfig (`client-key-data`, normalized to `client_key_data`).
  'client_key_data',
  // ADR 0085: the install command of an edge device carries its enrollment code.
  'install_command',
  'enrollment_code',
  'connection_string',
  'sas_token',
  'session_token',
  'token',
  'access_token',
  'refresh_token',
  'id_token',
  'api_key',
  'apikey',
  'authorization',
  'docker_config_json',
  // ADR 0114 (KG2e, security review of 2026-11-09): a Kerberos keytab, the identifier of the sealed secret of the
  // root key of a managed KDC. graal-api returns them to no tool today; the net covers them if a body carried
  // them tomorrow.
  'keytab',
  'root_secret_id',
]);

/**
 * Suffixes that give away a secret whatever the prefix (`registry_password`, `bot_token`,
 * `bind_credential` — the bind password of an LDAP directory, `bindCredential` in Keycloak…).
 */
const SECRET_SUFFIX = /(_password|_secret|_token|_secret_key|_access_key|_credentials?)$/i;

export const REDACTED = '[redacted]';

export function isSecretKey(key: string): boolean {
  const normalized = key
    .replace(/([a-z])([A-Z])/g, '$1_$2')
    .replace(/-/g, '_')
    .toLowerCase();
  return SECRET_KEYS.has(normalized) || SECRET_SUFFIX.test(normalized);
}

/**
 * An edge enrollment code (ADR 0085 §7): `XXXX-XXXX`, alphabet `[A-Z2-9]` without `I` or `O`,
 * single-use, valid for 24 h — it is enough to enroll a box into the tenant.
 *
 * `code` CANNOT go into `SECRET_KEYS`: it is also the code of every contract error
 * (`DEVICE_NOT_FOUND`, `feature_disabled`…), which the agent must read. So the net masks `code`
 * by its VALUE: only a value of exactly this shape is removed.
 */
const ENROLLMENT_CODE = /^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/u;

function isEnrollmentCode(key: string, value: unknown): boolean {
  return key.toLowerCase() === 'code' && typeof value === 'string' && ENROLLMENT_CODE.test(value);
}

/**
 * The ONLY exception to the net (orchestration lot, 2026-10-10): the HMAC secret of a webhook
 * trigger, which the backend returns only at creation (and at rotation, which the catalog does not
 * expose). Masked, it would be lost: the agent could never sign a call, and the only recourse would
 * be a rotation in the console.
 *
 * Three locks, tested (`test/tools-more.test.ts`, "triggers"):
 * 1. the value is revealed only if it is wrapped in a `RevealedSecret` — a class instance that
 *    **only a tool's code** can build: a JSON body from the backend never contains one, so
 *    nothing the API would add tomorrow gets through there;
 * 2. the wrapper is honored only for a tool declared `revealsSecret: true` (`src/server.ts`);
 *    everywhere else it is masked like any secret. `test/contract.test.ts` requires
 *    `create_trigger` to be the only tool that declares it;
 * 3. the rest of that tool's output stays filtered: the `secret` of the trigger itself, as the
 *    API returns it, is masked; only the wrapped copy comes out, once.
 */
export class RevealedSecret {
  readonly value: string;
  readonly reason: string;
  constructor(value: string, reason: string) {
    this.value = value;
    this.reason = reason;
  }
}

export type RedactOptions = {
  /** Honor the `RevealedSecret`s (`revealsSecret` tool only). Default: no. */
  allowReveal?: boolean;
};

/**
 * A PEM private key, whatever its field name (security review of 2026-11-09, KG2e): masked by its VALUE.
 * A certificate or a PUBLIC key (the PKINIT anchor `ca_pem`) is not.
 */
const PRIVATE_KEY_PEM = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----/u;

/**
 * Deep copy where every value stored under a secret name is replaced with `[redacted]`, as is any string
 * that carries a PEM private key.
 */
export function redactSecrets(value: unknown, depth = 0, options: RedactOptions = {}): unknown {
  if (value instanceof RevealedSecret) return options.allowReveal ? value.value : REDACTED;
  if (typeof value === 'string' && PRIVATE_KEY_PEM.test(value)) return REDACTED;
  if (depth > 32 || value === null || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map((item) => redactSecrets(item, depth + 1, options));
  const out: Record<string, unknown> = {};
  for (const [key, inner] of Object.entries(value as Record<string, unknown>)) {
    out[key] =
      (isSecretKey(key) || isEnrollmentCode(key, inner)) &&
      inner !== null &&
      inner !== undefined &&
      inner !== '' &&
      !(options.allowReveal && inner instanceof RevealedSecret)
        ? REDACTED
        : redactSecrets(inner, depth + 1, options);
  }
  return out;
}
