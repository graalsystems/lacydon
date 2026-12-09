// SPDX-License-Identifier: Apache-2.0
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { JSON_MEDIA, MEDIA } from '../src/api/media.ts';
import { isSecretKey } from '../src/api/redact.ts';
import { REFUSED_CONNECTION_FIELDS } from '../src/tools/connections.ts';
import {
  DEFAULT_TOOL_COUNT,
  DESTRUCTIVE_TOOL_COUNT,
  exposedTools,
  READ_TOOL_COUNT,
  TOOLS,
  TOOL_COUNT,
  WRITE_TOOL_COUNT,
} from '../src/tools/index.ts';
import { LIVE_TOOLS } from './live-tools.ts';
import { RESOURCE_OPERATIONS } from '../src/resources.ts';

/**
 * Le contrat fait foi. Ce test est la garde qui empêche un outil de s'adosser à une opération
 * devinée : chaque couple (méthode, chemin, operationId) déclaré par un outil doit exister à
 * l'identique dans `backend/protocol/src/main/resources/merged.yaml`.
 *
 * Il vérifie aussi les invariants de conception de l'ADR 0022 : le compte des outils, aucun outil
 * adossé à une opération que le backend ne sert pas (repli 501), et `DELETE` réservé aux outils
 * marqués destructifs — eux-mêmes enregistrés seulement sur option.
 */

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '../../../..');

// Le contrat de référence est celui du backend ; la copie figée de `packages/api` sert de repli
// tant que les deux ne sont pas synchronisées (elles diffèrent aujourd'hui, cf. README).
const CANDIDATES = [
  join(repoRoot, 'backend/protocol/src/main/resources/merged.yaml'),
  join(repoRoot, 'web/packages/api/contract/merged.yaml'),
];

function loadContract(): {
  paths: Record<
    string,
    Record<
      string,
      { operationId?: string; responses?: Record<string, { content?: Record<string, unknown> }> }
    >
  >;
} {
  for (const candidate of CANDIDATES) {
    try {
      return parse(readFileSync(candidate, 'utf8')) as ReturnType<typeof loadContract>;
    } catch {
      continue;
    }
  }
  throw new Error(`Contrat introuvable. Cherché : ${CANDIDATES.join(', ')}`);
}

const contract = loadContract();

/**
 * Les opérations que le backend ne sert pas (elles répondent 501 par le repli du contrat). La
 * source est `backend/app/src/test/resources/contract/operations-sans-routeur.txt`, figée par
 * `OpenApiContractCoverageTest` ; tant qu'elle n'est pas sur `main` (et en CI, dont le clone est
 * sparse), la copie datée de `test/fixtures/` fait foi.
 */
function loadUnserved(): { source: string; operations: Set<string> } {
  for (const candidate of [
    join(repoRoot, 'backend/app/src/test/resources/contract/operations-sans-routeur.txt'),
    join(here, 'fixtures/operations-sans-routeur.txt'),
  ]) {
    try {
      const lines = readFileSync(candidate, 'utf8')
        .split('\n')
        .map((line) => line.trim())
        .filter((line) => line && !line.startsWith('#'));
      return { source: candidate, operations: new Set(lines) };
    } catch {
      continue;
    }
  }
  throw new Error('Liste des opérations sans routeur introuvable.');
}

const unserved = loadUnserved();

describe('contrat', () => {
  it('le contrat chargé est bien celui de graal (au moins 276 chemins, 462 opérations)', () => {
    const methods = ['get', 'post', 'put', 'patch', 'delete', 'head', 'options'];
    const operations = Object.values(contract.paths).flatMap((path) =>
      Object.keys(path).filter((key) => methods.includes(key)),
    );
    // 198 et 342 jusqu'au C7 (2026-09-28), qui a ajouté /data et /data?download : quatre
    // opérations que le backend servait sans que le contrat les déclare. 201 et 347 avec
    // rotateIdentitySecret (2026-09-29) ; 202 et 348 avec findAuditActions (R2.4, 2026-09-30) ;
    // 203 et 349 avec queryDataWarehouse (ADR 0020 §5, 2026-10-01) ; 205 et 352 avec
    // l'appartenance aux groupes (dette 18, 2026-10-03) ; 206 et 360 avec les routes hors contrat
    // relues (dette 52, 2026-10-03) ; 207 et 361 avec reprovisionTenantStorage (2026-10-03) ;
    // 209 et 363 avec startWorkspace et stopWorkspace (dette 58, 2026-10-06) ; 210 et 364 avec
    // createTicketChallenge (défi ALTCHA des tickets sans compte, SEC-8, 2026-10-06) ; 212 et 366
    // avec getMetricsForWorkspace et getMetricsForEndpoint (ADR 0053, 2026-10-10) ; 212 et 367 avec
    // stripeWebhook et updateTransaction, moins weird (POST /unused, ADR 0035), lot L01, 2026-10-10 ;
    // 214 et 369 avec cancelInvoice et createSepaDirectDebits (L01 vague 2, ADR 0038) ; 217 et 373
    // avec exportAuditActions et les routes du lot L09 (F8.10, F8.12, ADR 0039), intégration du
    // 2026-10-14 ; 220 et 381 au moins avec l'orchestration (2026-10-10) : backfills d'un job et d'un
    // workflow (8), tentatives d'étape (1), déclencheurs (8).
    // 265 et 448 au moins avec le contexte ai de l'ADR 0080 (passerelle LLM, RAG, agents, dérive, L08) ;
    // 276 et 462 avec le lot L07 (connexions, lignage, qualité, aperçu) et L12, intégration du 2026-10-14.
    // Depuis le 2026-10-10, un PLANCHER, comme ContractStabilityTest côté backend : les
    // lots ajoutent des opérations en parallèle, et le contrat ne fait que croître (règle 1) — une
    // opération RETIRÉE fait toujours tomber ce test.
    expect(Object.keys(contract.paths).length).toBeGreaterThanOrEqual(276);
    expect(operations.length).toBeGreaterThanOrEqual(462);
  });

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o existe dans le contrat',
    (_name, operation) => {
      const path = contract.paths[operation.path];
      expect(path, `chemin absent du contrat : ${operation.path}`).toBeDefined();
      const method = path![operation.method.toLowerCase()];
      expect(method, `méthode absente : ${operation.method} ${operation.path}`).toBeDefined();
      expect(method!.operationId).toBe(operation.operationId);
    },
  );

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o : le media type utilisé est celui du contrat',
    (_name, operation) => {
      const declared = new Set(
        Object.values(
          contract.paths[operation.path]![operation.method.toLowerCase()]!.responses ?? {},
        ).flatMap((response) => Object.keys(response.content ?? {})),
      );
      // Toutes les opérations appelées rendent au moins un media type propriétaire connu de MEDIA.
      const known = new Set<string>(Object.values(MEDIA));
      const vendor = [...declared].filter((type) => type.startsWith('application/vnd.graal.systems.'));
      const unknownTypes = vendor.filter((type) => !known.has(type) && type !== MEDIA.error);
      expect(
        unknownTypes,
        `media types non déclarés dans src/api/media.ts : ${unknownTypes.join(', ')}`,
      ).toEqual([]);
    },
  );
});

describe('les ressources (ADR 0123) ne lisent que des opérations du contrat', () => {
  it.each(RESOURCE_OPERATIONS.map((operation) => [operation.operationId, operation] as const))(
    '%s existe dans le contrat, en GET, hors du repli 501',
    (_id, operation) => {
      expect(operation.method).toBe('GET');
      const method = contract.paths[operation.path]?.[operation.method.toLowerCase()];
      expect(method, `${operation.method} ${operation.path} absent du contrat`).toBeDefined();
      expect(method!.operationId).toBe(operation.operationId);
      const line = `${operation.method} ${operation.path} ${operation.operationId}`;
      expect(unserved.operations.has(line), `${line} répond 501`).toBe(false);
    },
  );
});

describe('le backend sert chaque opération appelée', () => {
  // 67 lignes au 2026-09-28 ; VIDE depuis l'intégration du 2026-10-14 (L01 sert Stripe et retire
  // `weird`, L02 sert /models et /sessions) : on vérifie que le fichier a été lu, pas qu'il est plein.
  it('la liste des opérations sans routeur est chargée (vide depuis le 2026-10-14)', () => {
    expect(unserved.source).toMatch(/operations-sans-routeur\.txt$/u);
    expect(unserved.operations.size).toBe(0);
  });

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o n’est pas une opération du repli 501',
    (_name, operation) => {
      const line = `${operation.method} ${operation.path} ${operation.operationId}`;
      expect(unserved.operations.has(line), `${line} répond 501 (${unserved.source})`).toBe(false);
    },
  );
});

/** Arrêts sans perte, réversibles par un outil du catalogue (ADR 0033). */
const REVERSIBLE = new Set(['stop_workspace', 'stop_datastore']);

describe('règles de conception', () => {
  it('146 outils : 100 en lecture, 46 en écriture dont 7 destructifs (test_connection reclassé en écriture le 2026-11-26 : il lance un run de test ; ADR 0114 K2 : list_kerberos_realms, list_kerberos_identities ; ADR 0120 lot 5 : list_datastores, get_datastore, list_datastore_engines, create_datastore, scale_datastore, start_datastore, stop_datastore ; ADR 0114 KG2e : kerberos_kdc_status, kerberos_client_config ; ADR 0105 H5 : import_oozie ; ADR 0081 amendée le 2026-10-19 : set_job_notifications ; ADR 0083 §4 : get_run_report ; ADR 0085 : list_devices, get_device ; gouvernance du catalogue du 2026-10-19 : +5 lectures, +5 écritures ; ADR 0095 : get_secret_store, check_secret_store ; ADR 0102 : validate_workflow, create_workflow, update_workflow, decide_workflow_step ; ADR 0102 §6 : get_workflow_revisions)', () => {
    // +10 le 2026-10-19 (contrat 929e8437) : +5 lectures (preview_table, get_table_statistics,
    // get_table_history, list_glossary_terms, get_glossary_term), +5 écritures (set_table_owner,
    // set_table_tags, set_column_classification, certify_table, synchronize_catalog), aucun destructif.
    // +2 le 2026-10-27 (ADR 0095) : get_secret_store, check_secret_store — deux lectures, aucune écriture :
    // désigner, migrer ou retirer un coffre restent des gestes humains (les identifiants ne passent jamais
    // par un agent).
    // +4 le 2026-11-03 (ADR 0102) : validate_workflow (lecture, POST sans état), create_workflow,
    // update_workflow (apply par nom, PUT) et decide_workflow_step (écritures notifiées, aucun destructif).
    // +1 le 2026-11-04 (ADR 0102 §6) : get_workflow_revisions (lecture des révisions d'un workflow).
    // +2 le 2026-11-09 (ADR 0114, KG2e) : kerberos_kdc_status, kerberos_client_config — deux lectures ; aucune
    // émission de certificat, aucune keytab, aucun geste d'administration du KDC (test ci-dessous).
    // +7 le 2026-11-14 (ADR 0120, lot 5) : list_datastores, get_datastore, list_datastore_engines (lectures),
    // create_datastore, scale_datastore, start_datastore, stop_datastore (écritures ; stop garde les volumes,
    // réversible). Supprimer un magasin et régler la politique des moteurs restent des gestes humains (test ci-dessous).
    // +2 le 2026-11-25 (ADR 0114, lot K2, PR 5) : list_kerberos_realms, list_kerberos_identities — deux lectures ;
    // aucune écriture de realm ni d'identité (test ci-dessous). `create_connection` gagne `kerberos_identity_id`.
    // 2026-11-26 (ADR 0081, historique) : `test_connection` passe de la lecture à l'écriture — le test d'une connexion
    // kerbérisée (ADR 0114 K4) ou http en run (ADR 0071) lance un run qui consomme le quota. Même total, même défaut.
    expect(READ_TOOL_COUNT).toBe(100);
    expect(WRITE_TOOL_COUNT).toBe(46); // +1 : import_oozie (ADR 0105 H5) ; +4 : magasins gérés (ADR 0120) ; +1 : test_connection
    expect(DESTRUCTIVE_TOOL_COUNT).toBe(7);
    expect(TOOL_COUNT).toBe(146);
    expect(DEFAULT_TOOL_COUNT).toBe(139);
  });

  it('magasins gérés (ADR 0120) : trois lectures, quatre écritures, et JAMAIS de suppression ni de politique des moteurs', () => {
    for (const name of ['list_datastores', 'get_datastore', 'list_datastore_engines'])
      expect(TOOLS.find((tool) => tool.name === name)?.readOnly, name).toBe(true);
    for (const name of ['create_datastore', 'scale_datastore', 'start_datastore', 'stop_datastore']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool?.readOnly, name).toBe(false);
      expect(tool?.destructive ?? false, name).toBe(false);
    }
    // Supprimer un magasin (volumes compris) et régler la politique des moteurs (administrateur de la plateforme,
    // attestation de licence Neo4j Enterprise) restent des gestes humains, dans la console.
    const humanOnly = new Set([
      'deleteDataStore',
      'setDataStoreEngineDefaultPolicy',
      'setDataStoreEngineTenantPolicy',
      'deleteDataStoreEngineTenantPolicy',
    ]);
    for (const tool of TOOLS)
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
  });

  it('Kerberos géré (ADR 0114, KG2e) : deux lectures, et JAMAIS d’émission de certificat, de keytab ni de geste sur le KDC', () => {
    for (const name of ['kerberos_kdc_status', 'kerberos_client_config']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(
        tool!.operations.every((operation) => operation.method === 'GET'),
        name,
      ).toBe(true);
    }
    // L'addendum du 2026-11-08 : un certificat PKINIT se demande depuis le poste de l'utilisateur (`graal kinit`), qui
    // garde sa clé privée ; créer, modifier, supprimer le KDC ou un principal, une keytab : gestes humains (console).
    const humanOnly = new Set([
      'issueKerberosUserCertificate',
      'createManagedKdc',
      'updateManagedKdc',
      'deleteManagedKdc',
      'createManagedKdcPrincipal',
      'deleteManagedKdcPrincipal',
      'rotateManagedKdcPrincipal',
      'downloadManagedKdcKeytab',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
        if (operation.path.startsWith('/kerberos'))
          expect(operation.method, `${tool.name} → ${operation.path}`).toBe('GET');
        expect(operation.path.includes('/certificate'), `${tool.name} → ${operation.path}`).toBe(false);
        expect(operation.path.includes('/keytab'), `${tool.name} → ${operation.path}`).toBe(false);
      }
    }
  });

  it('realms et identités Kerberos (ADR 0114, K2) : deux lectures en GET, et JAMAIS de création, modification ni suppression', () => {
    const reads: Record<string, string> = {
      list_kerberos_realms: 'findKerberosRealms',
      list_kerberos_identities: 'findKerberosIdentities',
    };
    for (const [name, operationId] of Object.entries(reads)) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(tool!.destructive ?? false, name).toBe(false);
      expect(tool!.operations.map((operation) => [operation.method, operation.operationId])).toEqual([
        ['GET', operationId],
      ]);
    }
    // Un realm se déclare, une identité désigne une keytab ou un mot de passe de service : gestes humains (console).
    const humanOnly = new Set([
      'createKerberosRealm',
      'updateKerberosRealm',
      'deleteKerberosRealm',
      'createKerberosIdentity',
      'updateKerberosIdentity',
      'deleteKerberosIdentity',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
        if (operation.path.includes('/kerberos-identities') || operation.path.startsWith('/kerberos/realms'))
          expect(operation.method, `${tool.name} → ${operation.path}`).toBe('GET');
      }
    }
    // `create_connection` accepte l'identité par son id, jamais par une valeur de clé.
    const create = TOOLS.find((tool) => tool.name === 'create_connection')!;
    expect(Object.keys(create.inputShape)).toContain('kerberos_identity_id');
  });

  it('Kerberos géré : le SOURCE des outils ne nomme ni `me/certificate`, ni une keytab (appel non déclaré compris)', () => {
    const dir = fileURLToPath(new URL('../src/tools/', import.meta.url));
    const offenders = readdirSync(dir)
      .filter((file) => file.endsWith('.ts'))
      .filter((file) =>
        /me\/certificate|\/keytab\b|issueKerberosUserCertificate/u.test(
          readFileSync(`${dir}${file}`, 'utf8'),
        ),
      )
      // `kerberos.ts` les NOMME dans son commentaire d'en-tête pour dire qu'il ne les appelle jamais : seules ses
      // lignes de code comptent.
      .filter(
        (file) =>
          file !== 'kerberos.ts' ||
          readFileSync(`${dir}${file}`, 'utf8')
            .split('\n')
            .some((line) => !/^\s*(\*|\/\/|\/\*)/u.test(line) && /me\/certificate|\/keytab\b/u.test(line)),
      );
    expect(offenders).toEqual([]);
  });

  it('les devices edge (ADR 0085) : deux lectures, et aucun outil n’enrôle, ne modifie ni ne supprime un device', () => {
    for (const name of ['list_devices', 'get_device']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(
        tool!.operations.every((operation) => operation.method === 'GET'),
        name,
      ).toBe(true);
    }
    // ADR 0027 M12, ADR 0085 « Le parcours » : l'enrôlement (code, CSR, commande d'installation),
    // la bascule `trusted` et la suppression restent des gestes humains.
    const humanOnly = new Set([
      'createDevice',
      'updateDevice',
      'deleteDeviceById',
      'createEnrollment',
      'enrollEdgeDevice',
      'getEdgeInstallScript',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
      expect(
        tool.operations.some((operation) => operation.path.startsWith('/enrollments')),
        tool.name,
      ).toBe(false);
    }
  });

  it('les outils de l’ADR 0080 §7 sont là, tous en lecture', () => {
    const added = [
      'llm_chat',
      'list_llm_models',
      'list_rag_indexes',
      'search_documents',
      'ask_documents',
      'generate_pipeline',
      'describe_table',
      'get_drift',
      'list_agents',
      'list_agent_activity',
      'get_approval_status',
      'run_agent',
    ];
    for (const name of added) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
    }
  });

  it('toute écriture accepte approval_id (rejeu d’une action validée, ADR 0080 §6), aucune lecture', () => {
    // `get_approval_status` le prend aussi, mais pour LIRE la validation : il ne rejoue rien.
    for (const tool of TOOLS.filter((item) => item.name !== 'get_approval_status')) {
      expect(Object.keys(tool.inputShape).includes('approval_id'), tool.name).toBe(!tool.readOnly);
    }
  });

  it('aucun outil n’expose la décision sur une validation ni l’administration des politiques', () => {
    const humanOnly = new Set([
      'approveAgentAction',
      'rejectAgentAction',
      'createAgentPolicy',
      'updateAgentPolicy',
      'deleteAgentPolicy',
      'revokeAgent',
      'restoreAgent',
      'createLlmKey',
      'saveLlmBudget',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), tool.name).toBe(false);
    }
  });

  it('les 12 outils d’origine (ADR 0012 moins search, ADR 0026) gardent leur nom et leur ordre, en tête du catalogue', () => {
    const names = TOOLS.map((tool) => tool.name);
    expect(names.filter((name) => (LIVE_TOOLS as readonly string[]).includes(name))).toEqual([...LIVE_TOOLS]);
    expect(names.slice(0, 8)).toEqual(LIVE_TOOLS.slice(0, 8));
  });

  it('les noms sont uniques et en snake_case', () => {
    const names = TOOLS.map((tool) => tool.name);
    expect(new Set(names).size).toBe(names.length);
    for (const name of names) expect(name).toMatch(/^[a-z]+(_[a-z]+)*$/);
  });

  it('DELETE n’est appelé que par un outil destructif, et un outil destructif est une écriture', () => {
    for (const tool of TOOLS) {
      const deletes = tool.operations.some((operation) => operation.method === 'DELETE');
      if (deletes) expect(tool.destructive, `${tool.name} appelle DELETE`).toBe(true);
      // `stop_workspace` est la seule exception, nommée : l'espace arrêté garde ses fichiers et
      // `start_workspace` le ramène (ADR 0033) — rien n'est perdu, ce n'est pas un destructif.
      if (/^(delete|remove|destroy|drop|purge|cancel|stop)_/.test(tool.name) && !REVERSIBLE.has(tool.name)) {
        expect(tool.destructive, `${tool.name} a un nom destructif`).toBe(true);
      }
      if (tool.destructive) expect(tool.readOnly, tool.name).toBe(false);
    }
  });

  it('les outils destructifs sont exactement ceux-ci, et absents par défaut', () => {
    expect(TOOLS.filter((tool) => tool.destructive).map((tool) => tool.name)).toEqual([
      'cancel_run',
      'cancel_workflow_run',
      'delete_workspace',
      'delete_bucket_file',
      'delete_session',
      'cancel_backfill',
      'delete_trigger',
    ]);
    expect(exposedTools(false).some((tool) => tool.destructive)).toBe(false);
    expect(exposedTools(true)).toHaveLength(TOOL_COUNT);
  });

  it('un outil de lecture n’appelle ni PUT, ni PATCH, ni DELETE', () => {
    for (const tool of TOOLS.filter((item) => item.readOnly)) {
      for (const operation of tool.operations) {
        expect(['PUT', 'PATCH', 'DELETE'], `${tool.name} appelle ${operation.method}`).not.toContain(
          operation.method,
        );
      }
    }
  });

  it('PUT n’est appelé que par update_workflow, sur l’apply par nom (ADR 0102) : une édition reste un JSON Patch', () => {
    const putting = TOOLS.flatMap((tool) =>
      tool.operations
        .filter((operation) => operation.method === 'PUT')
        .map((operation) => [tool.name, operation.operationId]),
    );
    expect(putting).toEqual([['update_workflow', 'applyWorkflowByName']]);
  });

  it('seuls seize outils de lecture appellent un POST : vérification du coffre des secrets, low-code, SQL de lecture, prédiction d’un modèle, test et inspection d’une connexion, passerelle LLM, RAG, assistants et agents, validation d’un workflow, sans état', () => {
    const posting = TOOLS.filter(
      (tool) => tool.readOnly && tool.operations.some((operation) => operation.method === 'POST'),
    ).map((tool) => tool.name);
    expect(posting).toEqual([
      'verify_lowcode',
      'generate_lowcode_code',
      // ADR 0095 : la vérification écrit et relit une valeur témoin dans le coffre DU CLIENT ; rien dans graal.
      'check_secret_store',
      'render_template',
      'verify_dag',
      'query_sql',
      // `callProxyInfer` (ADR 0063) : interroger un modèle n'écrit rien, sous le droit de LECTURE de l'endpoint.
      'predict',
      // ADR 0080 : une complétion, une recherche, un DAG ou une description PROPOSÉS ne créent rien.
      'llm_chat',
      'search_documents',
      'ask_documents',
      'generate_pipeline',
      'describe_table',
      'run_agent',
      // Lot L07 : graal-api ouvre la connexion, liste ou lit un échantillon, et n'écrit rien. `test_connection`
      // n'y est plus depuis le 2026-11-26 : le test d'une connexion kerbérisée ou http en run LANCE UN RUN (écriture).
      'inspect_connection',
      // ADR 0102 : valider une définition de workflow n'écrit rien (POST …/workflows/validate).
      'validate_workflow',
    ]);
  });

  it('toute écriture notifie : elle déclare POST /notifications', () => {
    for (const tool of TOOLS.filter((item) => !item.readOnly)) {
      expect(
        tool.operations.some((operation) => operation.operationId === 'sendNotification'),
        tool.name,
      ).toBe(true);
    }
  });

  it('deux outils seulement percent le filet anti-secrets : create_trigger et set_job_notifications (secret d’un webhook, rendu à la création)', () => {
    expect(TOOLS.filter((tool) => tool.revealsSecret).map((tool) => tool.name)).toEqual([
      'create_trigger',
      'set_job_notifications',
    ]);
    // Ni l'un ni l'autre ne relit un secret : ils rendent ce que la création renvoie, une fois.
    const alerts = TOOLS.find((tool) => tool.name === 'set_job_notifications')!;
    expect(alerts.destructive).not.toBe(true);
    // Et il ne s'adosse à aucune opération de LECTURE de secret : il ne fait que rendre ce que la
    // création renvoie une fois (pas de rotation, pas de relecture).
    const trigger = TOOLS.find((tool) => tool.name === 'create_trigger')!;
    expect(trigger.operations.map((operation) => operation.operationId)).not.toContain('rotateTriggerSecret');
    expect(trigger.destructive).not.toBe(true);
  });

  it('aucun outil n’appelle le webhook public (callTriggerHook) : c’est l’émetteur externe qui le signe', () => {
    for (const tool of TOOLS) {
      expect(
        tool.operations.map((operation) => operation.operationId),
        tool.name,
      ).not.toContain('callTriggerHook');
    }
  });

  it('les opérations d’orchestration appelées ne déclarent que application/json (JSON_MEDIA, posé par les outils)', () => {
    const orchestration = TOOLS.flatMap((tool) => tool.operations).filter((operation) =>
      /\/(backfills|triggers|steps|revisions)(\/|$)/.test(operation.path),
    );
    expect(orchestration.length).toBeGreaterThanOrEqual(13);
    for (const operation of orchestration) {
      const declared = contract.paths[operation.path]![operation.method.toLowerCase()] as {
        requestBody?: { content?: Record<string, unknown> };
        responses?: Record<string, { content?: Record<string, unknown> }>;
      };
      const success = Object.entries(declared.responses ?? {})
        .filter(([status]) => status.startsWith('2'))
        .flatMap(([, response]) => Object.keys(response.content ?? {}));
      for (const type of success) expect(type, `${operation.operationId}`).toBe(JSON_MEDIA);
      for (const type of Object.keys(declared.requestBody?.content ?? {})) {
        expect(type, `${operation.operationId} (corps)`).toBe(JSON_MEDIA);
      }
    }
  });

  it('aucun outil n’expose l’opération qui rend la VALEUR d’un secret', () => {
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(operation.operationId, tool.name).not.toBe('findSecretDataById');
        expect(operation.operationId, tool.name).not.toBe('findSecretById');
      }
    }
  });

  it('les descriptions sont en anglais et assez longues pour guider un modèle', () => {
    for (const tool of TOOLS) {
      expect(tool.description.length, tool.name).toBeGreaterThan(40);
      expect(tool.description, tool.name).not.toMatch(/\b(le|la|les|des|une|est)\b/);
    }
  });

  it('aucun argument d’outil ne porte la VALEUR d’un secret : un nom de secret n’est déclaré que pour être refusé', () => {
    const refusedNames = new Set<string>(REFUSED_CONNECTION_FIELDS);
    for (const tool of TOOLS) {
      for (const [key, schema] of Object.entries(tool.inputShape)) {
        if (!isSecretKey(key) && !refusedNames.has(key)) continue;
        const parse = (schema as unknown as { safeParse: (value: unknown) => { success: boolean } })
          .safeParse;
        expect(parse('valeur').success, `${tool.name}.${key} accepte une valeur`).toBe(false);
        expect(parse(undefined).success, `${tool.name}.${key} doit rester facultatif`).toBe(true);
      }
    }
    // `create_connection` déclare chacun des noms refusés : zod ne les retire pas en silence.
    const create = TOOLS.find((tool) => tool.name === 'create_connection');
    expect(Object.keys(create!.inputShape)).toEqual(expect.arrayContaining([...REFUSED_CONNECTION_FIELDS]));
  });

  it('aucun outil ne prend le tenant en argument : il vient des identifiants du serveur', () => {
    for (const tool of TOOLS) {
      expect(Object.keys(tool.inputShape)).not.toContain('tenant');
      expect(Object.keys(tool.inputShape)).not.toContain('tenant_id');
      expect(Object.keys(tool.inputShape)).not.toContain('realm');
    }
  });

  it('le paquet épingle la version publiée du SDK MCP', () => {
    const declared = (
      JSON.parse(readFileSync(join(here, '../package.json'), 'utf8')) as {
        dependencies: Record<string, string>;
      }
    ).dependencies['@modelcontextprotocol/sdk'];
    // La carte `exports` du SDK masque son propre package.json : on le lit par le chemin.
    const installed = (
      JSON.parse(
        readFileSync(join(here, '../node_modules/@modelcontextprotocol/sdk/package.json'), 'utf8'),
      ) as { version: string }
    ).version;
    expect(declared).toBe(installed);
    // Version exacte, jamais une plage (règle du dépôt : savePrefix '').
    expect(declared).toMatch(/^\d+\.\d+\.\d+$/);
  });
});
