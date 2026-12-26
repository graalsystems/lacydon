// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
// The names are read where the API declares them, not copied here: a copy would drift as the mocks did.
// Like `test/openapi.ts` with the contract, this reads `backend/` beside `web/`.
import commonActions from '../../../../../../backend/app/src/main/java/graal/systems/security/rbac/CommonActions.java?raw';
import catalogue from '../../../../../../backend/app/src/main/java/graal/systems/iam/domain/PermissionCatalogue.java?raw';
import agentManager from '../../../../../../backend/app/src/main/java/graal/systems/ai/domain/AgentGovernanceManager.java?raw';
import gatewayManager from '../../../../../../backend/app/src/main/java/graal/systems/ai/domain/LlmGatewayManager.java?raw';
import llmManager from '../../../../../../backend/app/src/main/java/graal/systems/ai/domain/LlmAdminManager.java?raw';
import ragManager from '../../../../../../backend/app/src/main/java/graal/systems/ai/domain/RagManager.java?raw';

/** `public static final String X = S + TENANT + "/y";` — constants concatenated in declaration order. */
function javaConstants(source: string): string[] {
  const values = new Map<string, string>();
  for (const [, name, expression] of source.matchAll(/static final String (\w+) = ([^;]+);/gu)) {
    const parts = expression!.split('+').map((part) => part.trim());
    values.set(name!, parts.map((part) => values.get(part) ?? part.replaceAll('"', '')).join(''));
  }
  return [...values.values()].filter((value) => /^\/[a-z-]+\/[a-z]+$/u.test(value));
}

/** `actions.put("job", "read edit");` of the catalogue of custom roles. */
function catalogued(source: string): string[] {
  return [...source.matchAll(/actions\.put\("([a-z-]+)", "([a-z ]+)"\)/gu)].flatMap(([, resource, actions]) =>
    actions!.split(' ').map((action) => `/${resource}/${action}`),
  );
}

const KNOWN = new Set([
  ...javaConstants(commonActions),
  ...catalogued(catalogue),
  ...[agentManager, gatewayManager, llmManager, ragManager].flatMap(javaConstants),
]);
const RESOURCES = new Set([...KNOWN].map((name) => name.split('/')[1]));

const SOURCES = import.meta.glob<string>(
  ['/src/**/*.{ts,tsx}', '!/src/**/*.test.{ts,tsx}', '!/src/test/**'],
  {
    query: '?raw',
    import: 'default',
    eager: true,
  },
);

/**
 * Anything quoted like a permission, whatever carries it: a JSX prop, an object, a list, a helper. Not
 * in backticks: comments quote API paths that way.
 */
const NAME =
  /['"](\/[a-z-]+\/(?:\*|create|read|edit|update|delete|admin|grant|execute|run|cancel|inspect|use|write|decide|manage|view|list))['"]/gu;
/** Whatever is given as a permission, even with a verb nobody thought of. */
const GIVEN = /\bpermission(?:=\{?|:)\s*['"`](\/[^'"`]*)['"`]/gu;
/** The audit log names what was DONE (`action: '/job/create'`): not a permission. */
const AUDITED = /\baction(?::| ===)\s*['"`][^'"`]*['"`]/gu;

/** A computed name (`/${resource.type}/grant`) cannot be read from the source: it is left to its own tests. */
const known = (name: string): boolean =>
  name.includes('${') || (name.endsWith('/*') ? RESOURCES.has(name.split('/')[1]) : KNOWN.has(name));

describe('permission names', () => {
  it('reads the names of the API', () => {
    expect(KNOWN).toContain('/job/edit');
    expect(KNOWN).toContain('/run/create');
    expect(KNOWN).toContain('/llm/use');
    expect(KNOWN).toContain('/rag/write');
  });

  it('names no permission the API does not know, screens and mocks alike', () => {
    const unknown = Object.entries(SOURCES).flatMap(([file, source]) => {
      const code = source.replace(AUDITED, '');
      const names = [...code.matchAll(NAME), ...code.matchAll(GIVEN)].map(([, name]) => name!);
      return [...new Set(names)].filter((name) => !known(name)).map((name) => `${file}: ${name}`);
    });
    expect(unknown).toEqual([]);
  });
});
