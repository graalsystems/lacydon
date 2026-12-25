package graal.systems.app.contract;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The REST contract is stable (CLAUDE.md, rule 2): a change is <strong>additive</strong>,
 * never a removal. This test turns that rule into a replayable check.
 *
 * <p>The three numbers come from S1, which had measured them before and after the fix of the 91
 * {@code style: simple}: <strong>198 paths, 342 operations, 263 schemas</strong>. C7
 * (2026-09-28) added {@code /data} and {@code /data?download} — four operations that
 * {@code DataHandler} served without the contract declaring them: <strong>200 paths, 346
 * operations</strong>; on 2026-09-29, {@code POST /identities/{identityId}/secret}
 * ({@code rotateIdentitySecret}): <strong>201 paths, 347 operations</strong>; on 2026-09-30,
 * {@code GET /audit/actions} ({@code findAuditActions}, R2.4) and its three schemas
 * ({@code AuditAction}, {@code AuditPrincipalType}, {@code AuditResult}): <strong>202 paths,
 * 348 operations, 266 schemas</strong>; on 2026-10-01, {@code POST /datawarehouses/{datawarehouseId}/queries}
 * ({@code queryDataWarehouse}, ADR 0020 §5) and its three schemas: <strong>203 paths, 349 operations,
 * 269 schemas</strong>; on 2026-10-03, group membership ({@code findGroupMembers},
 * {@code addGroupMember}, {@code removeGroupMember}, debt 18): <strong>205 paths, 352 operations</strong>; on 2026-10-03 again, eight routes served outside the contract
 * enter it (debt 52: PATCH of bridge, group, runtime, runtime versions, warehouse changes, stream logs):
 * <strong>206 paths, 360 operations</strong>; on 2026-10-03 finally, the reprovisioning of a tenant's storage ({@code reprovisionTenantStorage}): <strong>207 paths, 361 operations</strong>;
 * on 2026-10-06, the ALTCHA challenge of tickets ({@code TicketChallenge}, #67): <strong>210 paths,
 * 364 operations, 270 schemas</strong>; then four schemas ({@code FollowedResource},
 * {@code LowCodeTemplateParameter}, {@code LowCodeTemplateMetadata}, {@code LowCodeVerifyReport},
 * {@code fix/contrat-social-lowcode}): <strong>274 schemas</strong>; on 2026-10-10 (lot L01, billing), the
 * Stripe webhook ({@code stripeWebhook}), the settlement of a transaction ({@code updateTransaction}) and three
 * schemas ({@code PaymentProviderConfiguration}, {@code BankTransferCoordinates}, {@code PaymentSetup}) come in,
 * and {@code POST /unused} ({@code weird}) GOES OUT — the only operation ever removed, by ADR 0035: a dummy
 * path that the legacy had written only to make its generator emit the {@code Message} model,
 * never routed. <strong>210 paths, 365 operations, 277 schemas</strong>; then (wave 2, 2026-10-11, ADR 0038)
 * the credit note ({@code cancelInvoice}) and the SEPA file ({@code createSepaDirectDebits}): <strong>212 paths,
 * 367 operations</strong>.
 * An addition leaves them
 * identical or increases them; a disappearance makes
 * them go down, and that is a bug.</p>
 *
 * <p>The assertions that follow also check, one by one, the four contract decisions
 * of S3 — so that the next regeneration of {@code merged.yaml} does not lose them silently.
 * The counterpart on the implementation side is in {@link ContractImplementationTest}.</p>
 */
class ContractStabilityTest {

    // 2026-10-10 (ADR 0053): getMetricsForWorkspace and getMetricsForEndpoint, two paths; lot L01:
    // stripeWebhook and updateTransaction come in, weird goes out; L01 wave 2 (ADR 0038): cancelInvoice and
    // createSepaDirectDebits; lot L09: exportAuditActions, costs per project, vault rotation (ADR 0039).
    // L09 wave 2 (domains, MFA), L05 (instance types), L06 (orchestration), L08 (ai context), L07
    // (connections, lineage, quality, preview), L12. Integration integ/complet of 2026-10-14: recounted on
    // merged.yaml (276 paths, 462 operations, 354 schemas); integration HEAD: 278, 464, 354. 2026-10-19
    // (workstream P2 "client errors"): POST /client-errors (reportClientError) and its schema
    // ClientErrorReport — 279, 465, 355. Catalog governance layer (2026-10-19, feat/catalogue-backend):
    // synchronization, snapshots, statistics, preview, usages, facets, glossary (+9 paths, +13 operations,
    // +17 schemas) — 288, 478, 372. Recounted on 2026-10-23 on merged.yaml: 297, 487, 389; infrastructure by
    // kubeconfig and namespace (feat/infra-kubeconfig-namespace): POST /infrastructures/{id}/check
    // (checkInfrastructure) and its two schemas InfrastructureCheck, InfrastructureRightCheck — 298, 488, 391.
    // 2026-10-26 (ADR 0089, workstreams 4 and 5): getSubscriptionUsage (GET /subscription-usage) and its schema
    // SubscriptionUsage; the utilization rate fields of ProjectCost — 299, 489, 392. 2026-10-27 (decision D6):
    // the cap of a tenant by the platform administrator — findTenantQuotas, setTenantQuota,
    // deleteTenantQuota and the schema QuotaLimit; recounted on merged.yaml: 301, 492, 394.
    // 2026-10-27 (ADR 0095): the tenant's external vault, /secret-store (+3 paths, +5 operations, +7 schemas
    // SecretStore*), and the 502 response of the /secrets operations — recounted with the parser after rebase on
    // main: 307, 500, 401. 2026-10-30: StreamPage (GET /streams declared an array, the server returns a page) —
    // recounted: 309, 502, 402. 2026-11-03 (ADR 0102): decision on an approval, validation of a workflow, ten step
    // schemas — 311, 504, 412. 2026-11-04 (ADR 0102 §6): revisions of a workflow (list, one revision) and
    // WorkflowRevision — 313, 506, 413. 2026-11-05 (ADR 0111): measures of a run — getRunMeasures,
    // getJobMeasureNames, getJobMeasureSeries and five RunMeasure* schemas; recounted with the parser on
    // merged.yaml: 319, 512, 437. 2026-11-06: the outbound flows of connections (findConnectionEgressFlows, GET
    // /connections/egress-flows) and its three ConnectionEgress* schemas — recounted with the parser (PyYAML) on
    // merged.yaml: 321, 514, 444. 2026-11-09 (ADR 0114, lot KG2b): PATCH /kerberos/kdc, GET
    // /kerberos/kdc/me/client-config, POST /kerberos/kdc/me/certificate and four schemas (ManagedKdcUpdate,
    // KerberosClientConfig, KerberosCertificateRequest, KerberosCertificate) — recounted with the parser (PyYAML)
    // on merged.yaml: 328, 525, 452. 2026-11-09 (ADR 0114, lot KG2c): POST /kerberos/kdcproxy/{proxyId} (KKDCP
    // relay, anonymous) and POST /kerberos/kdc/principals/{principalId}/restore, without named schema — recounted
    // with the parser (PyYAML): 330, 527, 452. 2026-11-10 (ADR 0113, follow-up 3): POST
    // /datawarehouses/{datawarehouseId}/rotate (rotateDataWarehouse), without schema — recounted with the parser
    // (PyYAML) on merged.yaml: 334, 532, 456 (333, 531, 456 on main before this lot). 2026-11-14 (ADR 0120, lot
    // 2): the non-SQL managed stores — /datastores (CRUD, start, stop, logs, inspect), /datastore-engines and
    // /tenants/{tenantId}/datastore-engines/{engine} (+9 paths, +13 operations) and twelve DataStore*
    // schemas — recounted with the parser (PyYAML) on merged.yaml: 343, 545, 468.
    // 2026-11-14 (ADR 0119): POST /datawarehouses/{datawarehouseId}/promote and the AdoptOptions schema — 344,
    // 546, 470. 2026-11-16 (ADR 0121): SCIM provisioning of a tenant — /scim/configuration (GET, PUT, DELETE),
    // /scim/configuration/token (POST) and the SCIM server /scim/v2/{tenantId}/{Users,Groups,ServiceProviderConfig,
    // ResourceTypes,Schemas} (15 public operations), fourteen Scim* schemas — recounted with the parser (PyYAML) on
    // merged.yaml: 354, 566, 484 (345, 547, 470 on main before this lot).
    // 2026-11-25 (ADR 0114, lot K2, contract PR): /kerberos/realms[/{realmId}] and
    // /projects/{projectId}/kerberos-identities[/{identityId}] (+4 paths, +10 operations, served as 501
    // kerberos.realms / kerberos.identities until the resources PR) and the schemas KerberosRealm,
    // KerberosIdentity — recounted with the parser (PyYAML) on merged.yaml: 360, 579, 487 (356, 569, 485 on main
    // before this lot).
    // 2026-12-24 (ADR 0130): GET /modules (findPlatformModules) and the schemas PlatformModules, PlatformModule —
    // recounted with the parser (PyYAML) on merged.yaml: 362, 581, 494 (361, 580, 492 on main before this lot).
    // Custom roles that carry permissions: GET /permissions/catalog (+1 path, +1 operation) and
    // PUT /roles/{roleId}/permissions (+1 operation) — with the line above: 363, 583.
    // 2026-12-24 (ADR 0135): maintenance of a lake table (+2 paths, +3 operations, +3 schemas TableMaintenance*);
    // with the lines above: 365, 586, 497.
    // 2026-12-25 (ADR 0133): POST /lake-decisions/{tenantId}/{datawarehouseId}/{question} (decideLakeAccess) and the schemas
    // LakeQuestion, LakeDecision — recounted with the parser (PyYAML) on merged.yaml: 366, 587, 499.
    // ADR 0138, personal tokens: /me/tokens and /users/{userId}/tokens (+4 paths, +5 operations, +2 schemas) — 370, 592, 501.
    // ADR 0140: GET /connections/kinds (+1 path, +1 operation) and ModuleOptions, ConnectionKind,
    // ConnectionKindSslMode (+3 schemas) — 371, 593, 504.
    // ADR 0137: GET /projects/{projectId}/export, POST /projects/{projectId}/imports/project and PUT
    // /projects/{projectId}/triggers/by-name/{name} (+3 paths, +3 operations), and seven schemas — 374, 596, 511.
    // ADR 0139: GET /me/sql-endpoint (describeSqlEndpoint) and the schema SqlEndpoint — 375, 597, 512.
    private static final int PATHS = 375;
    private static final int OPERATIONS = 597;
    // 2026-11-14 (ADR 0118): DbmateOptions (+1 schema) — 343, 545, 469.
    // 2026-12-12 (ADR 0120): the ecphoria engine — EcphoriaDataStoreOptions, EcphoriaEmbedding, EcphoriaClientKey,
    // EcphoriaExternalClient (+4 schemas, no path) — recounted with the parser (PyYAML) on merged.yaml: 360, 579, 492.
    private static final int SCHEMAS = 512;

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "put", "post", "delete", "patch", "head", "options", "trace");

    private static final Map<String, Object> MERGED = load("merged.yaml");
    private static final Map<String, Object> COMMON = load("common-v100.yaml");

    @Test
    @DisplayName("the contract has lost neither a path, nor an operation, nor a schema")
    void theContractHasLostNothing() {
        Map<String, Object> paths = section(MERGED, "paths");
        long operations = paths.values().stream()
                .filter(Map.class::isInstance)
                .flatMap(path -> ((Map<?, ?>) path).keySet().stream())
                .filter(key -> HTTP_METHODS.contains(String.valueOf(key)))
                .count();

        assertThat(paths).as("paths of merged.yaml").hasSizeGreaterThanOrEqualTo(PATHS);
        assertThat(operations).as("operations de merged.yaml").isGreaterThanOrEqualTo(OPERATIONS);
        assertThat(schemas(MERGED)).as("schemas de merged.yaml").hasSizeGreaterThanOrEqualTo(SCHEMAS);
    }

    @Test
    @DisplayName("decision 1 — Error carries a field level (FieldError)")
    void errorCarriesAFieldLevel() {
        Map<String, Object> error = schema(COMMON, "Error");
        Map<String, Object> properties = section(error, "properties");

        assertThat(properties).containsKeys("code", "message", "reason", "hint", "errors");
        assertThat(section(properties, "errors")).containsEntry("type", "array");
        assertThat(section(section(properties, "errors"), "items"))
                .containsEntry("$ref", "#/components/schemas/FieldError");

        Map<String, Object> fieldError = schema(COMMON, "FieldError");
        assertThat(section(fieldError, "properties")).containsKeys("field", "code", "message");
    }

    @Test
    @DisplayName("decision 2 — GET /projects does return an ARRAY, like the handler")
    void findProjectsReturnsAnArray() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/projects"), "get");
        Map<String, Object> ok = section(section(get, "responses"), "200");
        Map<String, Object> media = section(section(ok, "content"), "application/vnd.graal.systems.v1.project+json");
        Map<String, Object> schema = section(media, "schema");

        // ProjectHandler#findProjects does collectList().bodyValue(List<Project>): a bare array.
        // So it is NOT the contract that was wrong, it is the console's MSW mock, which returns
        // a Spring page with parameters that the contract does not even declare.
        assertThat(schema).containsEntry("type", "array");
        assertThat(section(schema, "items")).containsEntry("$ref", "#/components/schemas/Project");
        assertThat(get).doesNotContainKey("parameters_page");
    }

    /**
     * 2026-10-30 — the only NON-additive fix of a response, and why it is allowed.
     *
     * <p>{@code StreamHandler#findStreams} has returned {@code Mono<Page<Stream>>} (through {@code PageUtils}, 20 by
     * default) since the legacy import: the server has NEVER emitted the bare array that {@code merged.yaml}
     * declared (the original {@code system-v100.yaml} already declared {@code StreamPage}, lost in the merge).
     * A client generated on the array broke on the first response — the console went down in prod on
     * 2026-10-30. Fixing the declaration therefore changes no served byte; it is the contract that catches up with
     * the wire, as for the 18 other paginated lists ({@code JobPage}, {@code BridgePage}…), with their
     * {@code page}/{@code size}. The runtime guard is {@code ListShapeContractTest}, which compares the
     * shape REALLY served by each list of the contract with its declaration.</p>
     */
    @Test
    @DisplayName("GET /streams returns a StreamPage, like the handler, and declares page and size (2026-10-30)")
    void findStreamsReturnsAPage() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/streams"), "get");
        Map<String, Object> ok = section(section(get, "responses"), "200");
        Map<String, Object> media = section(section(ok, "content"), "application/vnd.graal.systems.v1.stream+json");

        assertThat(section(media, "schema")).containsEntry("$ref", "#/components/schemas/StreamPage");
        assertThat(((List<?>) get.get("parameters")).stream()
                .filter(Map.class::isInstance)
                .map(p -> String.valueOf(((Map<?, ?>) p).get("name")))
                .toList())
                .contains("page", "size");
        assertThat(schema(MERGED, "StreamPage").toString()).contains("common-v100.yaml#/components/schemas/Page", "#/components/schemas/Stream");
    }

    @Test
    @DisplayName("arbitrage 3 — Graph expose compatible_framework")
    void graphExposesCompatibleFramework() {
        Map<String, Object> properties = section(schema(MERGED, "Graph"), "properties");

        assertThat(properties).containsKey("compatible_framework");
        assertThat(section(properties, "compatible_framework")).containsEntry("type", "array");
        assertThat(section(section(properties, "compatible_framework"), "items")).containsEntry("type", "string");
        // The historical storage remains declared: the addition replaces nothing.
        assertThat(properties).containsKey("metadata");
    }

    @Test
    @DisplayName("decision 4 — Notification1.vars is an object, no longer a string")
    void notificationVarsIsAnObject() {
        Map<String, Object> vars = section(section(schema(MERGED, "Notification1"), "properties"), "vars");

        assertThat(vars).containsEntry("type", "object");
        assertThat(vars).containsKey("additionalProperties");
    }

    @Test
    @DisplayName("findPermissions does declare principal_type and principal_id as query parameters")
    void findPermissionsDeclaresItsPrincipal() {
        Map<String, Object> get = section(section(section(MERGED, "paths"), "/permissions"), "get");
        List<?> parameters = (List<?>) get.get("parameters");

        assertThat(parameters).isNotNull();
        assertThat(parameters.stream()
                .filter(Map.class::isInstance)
                .map(p -> String.valueOf(((Map<?, ?>) p).get("name")))
                .toList())
                .contains("resource_type", "resource_id", "principal_type", "principal_id");
    }

    /**
     * 2026-11-12 — the second NON-additive fix of a request schema, and why it is allowed (ADR 0102 §7).
     *
     * <p>The {@code agent} step had a third provider, added on 2026-11-04, which filed a ticket in the PRIVATE
     * REST API of another product (its contract copied here, a personal token with full scope in the connection).
     * It was never run against that product, no client uses it, and it contradicted the two-products rule
     * (ADR 0082 §2: they only talk to each other through public protocols). It leaves the enumeration, with the
     * seven fields that existed only for it. What a client that still sends it sees: 400 {@code WORKFLOW_INVALID}
     * that names the provider and those that exist, on write as on launch — never a fallback to {@code llm}, nor
     * a 501 (nothing is "off": the value no longer exists). Guard of the rest: {@code AgentProvidersTest}.</p>
     */
    @Test
    @DisplayName("AgentTask.provider now enumerates only llm and a2a; the fields of the removed provider are gone (2026-11-12)")
    @SuppressWarnings("unchecked")
    void agentProvidersAreLlmAndA2aOnly() {
        java.util.List<Map<String, Object>> allOf = (java.util.List<Map<String, Object>>) schema(MERGED, "AgentTask").get("allOf");
        Map<String, Object> properties = section(allOf.get(1), "properties");

        assertThat((java.util.List<Object>) section(properties, "provider").get("enum")).containsExactly("llm", "a2a");
        assertThat(properties).containsKeys("prompt", "system", "model", "rag_index_id", "output_format", "temperature", "max_tokens",
                        "connection_id", "path", "poll_interval_seconds")
                .doesNotContainKeys("agent_project", "agent_workflow", "title", "fields", "labels", "budget_usd", "accept_outcomes");
    }

    // --- outillage -----------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String name) {
        try (InputStream in = ContractStabilityTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " missing from the classpath (protocol module)");
            }
            return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        } catch (Exception e) {
            throw new IllegalStateException("Can not read " + name, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> parent, String key) {
        Object value = parent.get(key);
        assertThat(value).as("section %s", key).isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }

    @Test
    @DisplayName("no secret field in the contract: neither card cvc nor SMTP credentials in MailNotification (2026-10-02)")
    void noSecretFieldsInTheContract() {
        // MailNotification: allOf [Notification, {properties}]; the sender and the SMTP server
        // come from the tenant metadata, never from a request.
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> allOf = (java.util.List<Map<String, Object>>) schema(MERGED, "MailNotification").get("allOf");
        Map<String, Object> mail = section(allOf.get(1), "properties");
        assertThat(mail).containsKeys("to", "subject").doesNotContainKeys("from", "username", "password", "host", "port");
        // PCI: a cvc is never requested nor kept (CreditCardDetailsMixin ignores it).
        assertThat(load("common-v100.yaml").toString()).doesNotContain("cvc");
        assertThat(MERGED.toString()).doesNotContain("cvc=");
    }

    private static Map<String, Object> schemas(Map<String, Object> document) {
        return section(section(document, "components"), "schemas");
    }

    private static Map<String, Object> schema(Map<String, Object> document, String name) {
        return section(schemas(document), name);
    }

    /** The protocol files that describe operations (common-v100.yaml has none). */
    static final java.util.List<String> PROTOCOL = java.util.List.of("merged.yaml", "admin-code-v100.yaml", "billing-v100.yaml",
            "code-v100.yaml", "firewall-v100.yaml", "iam-v100.yaml", "internal-code-v100.yaml", "internal-timeline-v100.yaml",
            "meta-v100.yaml", "notification-v100.yaml", "quota-v100.yaml", "search-v100.yaml", "support-v100.yaml",
            "system-v100.yaml", "tenant-v100.yaml", "timeline-v100.yaml");

    @Test
    @DisplayName("every operation declares 503 DATABASE_BUSY and 504 DATABASE_TIMEOUT, with Retry-After (2026-10-03)")
    @SuppressWarnings("unchecked")
    void everyOperationDeclaresDatabaseUnavailability() {
        // All operations touch the database, public ones included (POST /devices, POST /tickets,
        // realm lookup): graal-api returns explicit 503/504 when it does not serve in time
        // (DatabaseUnavailable, lock_timeout, statement_timeout, pool).
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String file : PROTOCOL) {
            Map<String, Object> paths = section(load(file), "paths");
            paths.forEach((path, item) -> ((Map<String, Object>) item).forEach((method, op) -> {
                if (op instanceof Map<?, ?> operation && operation.get("responses") instanceof Map<?, ?> responses) {
                    for (String code : new String[]{"503", "504"}) {
                        Object response = responses.containsKey(code) ? responses.get(code) : responses.get(Integer.valueOf(code));
                        if (!(response instanceof Map<?, ?> r) || !(r.get("headers") instanceof Map<?, ?> headers) || !headers.containsKey("Retry-After")) {
                            missing.add(file + " " + method + " " + path + " " + code);
                        }
                    }
                }
            }));
        }
        assertThat(missing).as("operations without 503/504 (with Retry-After)").isEmpty();
    }

    /**
     * #484 (2026-10-30) found that 18 paginated lists declared a default {@code size} of 200 while the server serves
     * 20 ({@code PageUtils}, {@code SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE}, since the legacy). Decision
     * of 2026-10-31: it is the DECLARATION that catches up with the server, not the reverse. No served byte
     * changes; moving the server to 200 would have multiplied by ten, without warning, the response of any client
     * that omits {@code size} (the MCP tools, whose response goes into a model's context), while no known client
     * counted on 200 (the only console caller without {@code size}, {@code listGraphs}, now reads all pages). The
     * default of a parameter is documentation; a generated client does not send it. {@code findTables} ignores
     * {@code page}/{@code size} (all the tables, an array): it no longer declares a size default, and says so. The
     * runtime guard is {@code ListShapeContractTest}, which compares the {@code size} served without parameter
     * with the declared default.
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the declared default of size is the one the server serves (20), in each contract file (2026-10-31)")
    void declaredPageSizeDefaultIsTheServedOne() {
        String served = graal.systems.rest.SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE;
        java.util.List<String> wrong = new java.util.ArrayList<>();
        int checked = 0;
        for (String file : PROTOCOL) {
            Map<String, Object> contract = load(file);
            Map<String, Object> components = contract.get("components") instanceof Map<?, ?> c ? (Map<String, Object>) c : Map.of();
            Map<String, Object> shared = components.get("parameters") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
            for (Map.Entry<String, Object> path : section(contract, "paths").entrySet()) {
                for (Map.Entry<String, Object> method : ((Map<String, Object>) path.getValue()).entrySet()) {
                    if (!(method.getValue() instanceof Map<?, ?> op) || !(op.get("parameters") instanceof List<?> parameters)) {
                        continue;
                    }
                    for (Object parameter : parameters) {
                        Map<?, ?> param = (Map<?, ?>) parameter;
                        if (param.get("$ref") instanceof String ref && shared.get(ref.substring(ref.lastIndexOf('/') + 1)) instanceof Map<?, ?> resolved) {
                            param = resolved;
                        }
                        if (!"size".equals(param.get("name")) || !"query".equals(param.get("in")) || !(param.get("schema") instanceof Map<?, ?> schema)) {
                            continue;
                        }
                        checked++;
                        Object declared = schema.get("default");
                        if (declared != null && !served.equals(String.valueOf(declared))) {
                            wrong.add(file + " " + method.getKey() + " " + path.getKey() + ": " + declared);
                        }
                    }
                }
            }
        }
        assertThat(wrong).as("size declared by default as something other than %s", served).isEmpty();
        assertThat(checked).as("size parameters reviewed").isGreaterThanOrEqualTo(20);

        Map<String, Object> tables = section(section(section(MERGED, "paths"), "/datawarehouses/{datawarehouseId}/tables"), "get");
        Map<?, ?> size = ((List<?>) tables.get("parameters")).stream()
                .map(p -> (Map<?, ?>) p)
                .filter(p -> "size".equals(p.get("name")))
                .findFirst().orElseThrow();
        assertThat(String.valueOf(size.get("description"))).startsWith("Ignored");
        assertThat(((Map<?, ?>) size.get("schema")).containsKey("default")).isFalse();
    }
}
