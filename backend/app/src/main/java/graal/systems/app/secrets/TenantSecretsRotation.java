package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.domain.AgentGovernanceManager;
import graal.systems.ai.domain.LlmAdminManager;
import graal.systems.billing.domain.InvoiceSigningKeys;
import graal.systems.billing.payment.ManualPaymentProviderAdapterImpl;
import graal.systems.core.ConflictException;
import graal.systems.core.SharedConstants;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.extension.SealedValueOwner;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.support.SubscriptionTicketSecrets;
import graal.systems.system.GitRepositories;
import graal.systems.system.domain.TriggerManager;
import graal.systems.system.domain.notifications.NotificationSecrets;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * <strong>The rotation of the tenant vault root</strong> (ADR 0039, 2026-10-10): re-reads
 * every sealed value of the database and takes it over under the CURRENT root — re-wrapping of the data
 * key for an {@code enc:v2:} value of a previous root, full resealing for an
 * {@code enc:v1:} value — then says how many values still carry each root. Once none
 * carries the old one anymore, it is removed from {@code GRAAL_SECRETS_PREVIOUS_SALT_KEYS}.
 *
 * <h2>Where the sealed values live (and their AES-GCM associated data)</h2>
 * <table>
 *   <tr><td>{@code s_tenant.tenant.metadata}</td><td>JSON object; key = the metadata name</td></tr>
 *   <tr><td>{@code s_iam.identity_provider.client_secret}</td><td>{@code
 *   identity-provider:<id>:client_secret}</td></tr>
 *   <tr><td>{@code s_iam.identity.secret}</td><td>{@code identity:<id>}</td></tr>
 *   <tr><td>{@code s_system.secret.data}</td><td>{@code secret/<id>}</td></tr>
 *   <tr><td>{@code s_system.infrastructure.target}</td><td>{@code kubeconfig} field; {@code
 *   kubeconfig:infrastructure:<id>}</td></tr>
 *   <tr><td>{@code s_system.device.target}</td><td>{@code kubeconfig} field; {@code
 *   kubeconfig:device:<id>}</td></tr>
 *   <tr><td>{@code s_system.secret_store.credentials}</td><td>{@code secret-store:<tenant>:credentials} (
 *   ADR 0095)</td></tr>
 *   <tr><td>{@code s_system.infrastructure.metadata}</td><td>JSON object; {@code
 *   infrastructure:<id>:metadata:<key>}, sealed
 *       under the tenant of the row, {@code graal-admin} for a global infrastructure (2026-10-30)</td></tr>
 *   <tr><td>{@code s_system.infrastructure_tenant_configuration.metadata}</td><td>JSON object;
 *       {@code infrastructure-tenant-configuration:<id>:metadata:<key>}, sealed under the tenant of the row
 *       (2026-10-31)</td></tr>
 *   <tr><td>{@code s_billing.sepa_mandate.iban}</td><td>{@code sepa-mandate:<reference>:iban}</td></tr>
 *   <tr><td>{@code s_billing.signing_key.private_key}</td><td>{@code signing-key:<id>}, sealed under
 *       {@link InvoiceSigningKeys#SEALING_CONTEXT}, or under the name of the versions up to 0.2.2 until graal-api has
 *       moved it</td></tr>
 *   <tr><td>{@code s_ai.llm_provider.api_key}</td><td>{@code llm-provider:<id>:api_key}</td></tr>
 *   <tr><td>{@code s_ai.agent_approval.body_sealed}</td><td>{@code agent-approval:<id>:body}</td></tr>
 *   <tr><td>{@code s_system.run_trigger.secret}</td><td>{@code trigger:<id>:secret}</td></tr>
 *   <tr><td>{@code s_system.notification_secret.secret}</td><td>{@code notification:<id>:secret}</td></tr>
 *   <tr><td>{@code s_system.job.options}</td><td>{@code repository.password} field; {@code
 *   job:<id>:git-password}</td></tr>
 *   <tr><td>{@code s_support.ticket.details}</td><td>{@code contact.password} and {@code
 *   payment_method.metadata.sepa_sealed_iban} fields, sealed under {@code graal-admin}</td></tr>
 * </table>
 * A new sealed column MUST have its line here ({@code SealedValuesAreRotatedTest} fails for a class that seals
 * without one). The add-on modules hand over theirs themselves ({@link SealedValueOwner}, ADR 0130).
 *
 * <h2>Not sealed, but derived from the root</h2>
 * The credentials written in the Deployments of the serving endpoints: {@link ServingKeysRotation}.
 *
 * <h2>Safety</h2>
 * <ul>
 *   <li>Each write is CONDITIONAL ({@code where <column> = :old}): a concurrent
 *       write wins and replaying has no effect. A write that touches no row counts as {@code failed}: the row may
 *       still hold the previous root, so the pass is not complete and the next one takes it over.</li>
 *   <li>An unreadable value (unknown root, corrupted value) does not stop the rotation: it is
 *       counted as {@code failed} and named (table, row) in the log — never its value.</li>
 *   <li>Once per process, when this replica takes the LEAD (same election as run monitoring), and
 *       only if {@code graal.secrets.rotation.on-startup} ({@code true} by default).</li>
 * </ul>
 */
@Slf4j
@Component
public class TenantSecretsRotation {

    /**
     * A column that carries a sealed value.
     *
     * @param jsonPath the dot-separated path of the value in a JSON column, {@code null} = the column itself
     * @param idColumn the column that names the row
     * @param owner    the SQL expression of the organization that sealed the value
     * @param names    the names the vault may know that organization by, tried in this order
     * @param aad      the vault key of the value, from {id, organization}
     */
    record Location(String table, String column, String jsonPath, String idColumn, String owner,
                    Function<String, List<String>> names, Function<String[], String> aad) {
        Location(String table, String column, String jsonPath, String idColumn, String owner, Function<String[], String> aad) {
            this(table, column, jsonPath, idColumn, owner, List::of, aad);
        }

        Location(String table, String column, String jsonPath, Function<String[], String> aad) {
            this(table, column, jsonPath, "id", "tenant_id", aad);
        }
    }

    private static final String PLATFORM_OWNER = "'" + SharedConstants.ADMIN_TENANT + "'";

    static final List<Location> LOCATIONS = List.of(
            new Location("s_iam.identity_provider", "client_secret", null, row -> "identity-provider:" + row[0] + ":client_secret"),
            new Location("s_iam.identity", "secret", null, row -> "identity:" + row[0]),
            new Location("s_system.secret", "data", null, row -> "secret/" + row[0]),
            new Location("s_system.infrastructure", "target", "kubeconfig", row -> "kubeconfig:infrastructure:" + row[0]),
            new Location("s_system.device", "target", "kubeconfig", row -> "kubeconfig:device:" + row[0]),
            // ADR 0095: the credentials of a tenant's external vault (id = tenant_id).
            new Location("s_system.secret_store", "credentials", null, row -> "secret-store:" + row[1] + ":credentials"),
            new Location("s_billing.sepa_mandate", "iban", null, "reference", "tenant_id",
                    row -> ManualPaymentProviderAdapterImpl.ibanKey(row[0])),
            // Its name cannot be written in SQL.
            new Location("s_billing.signing_key", "private_key", null, "id", "'" + InvoiceSigningKeys.FORMER_SEALING_CONTEXT + "'",
                    former -> List.of(InvoiceSigningKeys.SEALING_CONTEXT, former), row -> InvoiceSigningKeys.sealKey(row[0])),
            new Location("s_ai.llm_provider", "api_key", null, row -> LlmAdminManager.providerKeyName(row[0])),
            // All statuses: the body of a decided approval is still shown.
            new Location("s_ai.agent_approval", "body_sealed", null, row -> AgentGovernanceManager.sealKey(row[0])),
            new Location("s_system.run_trigger", "secret", null, row -> TriggerManager.secretKey(row[0])),
            new Location("s_system.notification_secret", "secret", null, row -> NotificationSecrets.secretKey(row[0])),
            // The one copy of a job's git password that is opened again: a launch reads the job.
            new Location("s_system.job", "options", "repository.password", row -> GitRepositories.passwordKey(row[0])),
            // Subscription tickets are sealed by the platform, whoever they are filed under.
            new Location("s_support.ticket", "details", "contact.password", "id", PLATFORM_OWNER,
                    row -> SubscriptionTicketSecrets.PASSWORD_SEAL_KEY),
            new Location("s_support.ticket", "details", "payment_method.metadata." + SubscriptionTicketSecrets.SEALED_IBAN, "id",
                    PLATFORM_OWNER, row -> SubscriptionTicketSecrets.IBAN_SEAL_KEY));

    /**
     * The outcome of a pass (or of a state, without writing). {@code failed}: the values that could not be carried over
     * in this pass (unreadable, or their write touched no row).
     */
    public record Report(String currentKeyId, List<String> knownKeyIds, Map<String, Long> valuesByKeyId,
                         long resealed, long failed, List<ServingKeysRotation.Dependent> endpointsOnPreviousKey,
                         boolean complete) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> stores;
    private final ObjectProvider<LeaderElection> leaderElection;
    private final ObjectProvider<SealedValueOwner> modules;
    private final ObjectProvider<ServingKeysRotation> endpoints;
    private final boolean onStartup;
    private final AtomicBoolean running = new AtomicBoolean();

    public TenantSecretsRotation(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> stores,
                                 ObjectProvider<LeaderElection> leaderElection, ObjectProvider<SealedValueOwner> modules,
                                 ObjectProvider<ServingKeysRotation> endpoints,
                                 @Value("${graal.secrets.rotation.on-startup:true}") boolean onStartup) {
        this.databaseClient = databaseClient;
        this.stores = stores;
        this.leaderElection = leaderElection;
        this.modules = modules;
        this.endpoints = endpoints;
        this.onStartup = onStartup;
    }

    /**
     * Ready is not leading: the outgoing replica of a rolling update still leads when its replacement is ready, and a replica
     * alone is elected at a round of the election, not before. So the pass waits for the lead.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void rotateOnStartup() {
        if (!this.onStartup) {
            return;
        }
        this.leaderElection.getIfAvailable(() -> LeaderElection.ALWAYS).leadership()
                .filter(Boolean::booleanValue)
                .next()
                // Somebody asked for a pass first: it does the same work.
                .flatMap(leader -> rotate().onErrorResume(ConflictException.class, running -> Mono.empty()))
                .subscribe(
                        report -> {
                            if (report.resealed() > 0 || report.failed() > 0 || !report.endpointsOnPreviousKey().isEmpty()) {
                                log.info("Tenant vault: {} value(s) re-sealed under root {}, {} unreadable; remaining per root: {};"
                                                + " {} endpoint(s) still on a previous root", report.resealed(), report.currentKeyId(),
                                        report.failed(), report.valuesByKeyId(), report.endpointsOnPreviousKey().size());
                            }
                        },
                        error -> log.error("Tenant vault rotation interrupted ({})", error.getClass().getSimpleName()));
    }

    /** The state without writing anything: how many values carry each root. */
    public Mono<Report> status() {
        return pass(false);
    }

    /**
     * Takes over all the values that are not under the current root, then returns the state. One pass at a time on a
     * replica: {@link ConflictException} while another one runs.
     */
    public Mono<Report> rotate() {
        // Deferred: a pass that is built and never subscribed must not count as running.
        return Mono.defer(() -> {
            if (!this.running.compareAndSet(false, true)) {
                return Mono.error(new ConflictException(SharedErrorCodes.SECRETS_ROTATION_RUNNING.getError()));
            }
            return pass(true).doFinally(signal -> this.running.set(false));
        });
    }

    private Mono<Report> pass(boolean write) {
        TenantSecretStore store = this.stores.getIfAvailable();
        if (store == null) {
            return Mono.just(new Report(null, List.of(), Map.of(), 0, 0, List.of(), true));
        }
        Map<String, Long> byKid = new TreeMap<>();
        long[] resealed = {0};
        long[] failed = {0};
        Flux<Void> work = Flux.concat(
                tenants(store, write, byKid, resealed, failed),
                infrastructureMetadata(store, write, byKid, resealed, failed, "s_system.infrastructure", "infrastructure:"),
                infrastructureMetadata(store, write, byKid, resealed, failed, "s_system.infrastructure_tenant_configuration",
                        "infrastructure-tenant-configuration:"),
                Flux.fromIterable(LOCATIONS).concatMap(location -> location(store, location, write, byKid, resealed, failed)),
                Flux.fromStream(this.modules::orderedStream).concatMap(module -> module(store, module, write, byKid, resealed, failed)));
        ServingKeysRotation serving = this.endpoints.getIfAvailable();
        Mono<List<ServingKeysRotation.Dependent>> dependents = serving == null ? Mono.just(List.of()) : serving.pass(write);
        return work.then(dependents).map(onPreviousKey -> {
            String current = store instanceof graal.systems.vault.RoutingTenantSecretStore routing ? routing.currentKeyId() : null;
            List<String> known = new ArrayList<>(byKid.keySet());
            boolean complete = current != null && byKid.keySet().stream().allMatch(current::equals) && failed[0] == 0
                    && onPreviousKey.isEmpty();
            return new Report(current, known, Map.copyOf(byKid), resealed[0], failed[0], onPreviousKey, complete);
        });
    }

    private Flux<Void> tenants(TenantSecretStore store, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return this.databaseClient.sql("select id, metadata from s_tenant.tenant where metadata like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("metadata", String.class)})
                .all()
                .concatMap(row -> {
                    try {
                        JsonNode node = JSON.readTree(row[1]);
                        if (!(node instanceof ObjectNode object)) {
                            return Mono.<Void>empty();
                        }
                        boolean changed = false;
                        for (String field : new ArrayList<>(object.propertyNames())) {
                            JsonNode value = object.get(field);
                            if (value == null || !value.isString() || !store.isSealed(value.asString())) {
                                continue;
                            }
                            String next = reseal(store, write, List.of(row[0]), field, value.asString(), "s_tenant.tenant", row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        String json = JSON.writeValueAsString(object);
                        return update("update s_tenant.tenant set metadata = :next where id = :id and metadata = :old", "s_tenant.tenant",
                                row[0], json, row[1], countDiff(object, row[1], store), resealed, failed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation: metadata of tenant {} unreadable ({})", row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    /**
     * The secret metadata of an infrastructure (2026-10-30): a JSON object like a tenant's,
     * but the associated data names the row AND the key — same format as
     * {@code graal.systems.system.storage.job.jdbc.InfrastructureMetadataSecrets#key} — and a GLOBAL
     * infrastructure (without a tenant) is sealed under {@link SharedConstants#ADMIN_TENANT}.
     */
    private Flux<Void> infrastructureMetadata(TenantSecretStore store, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed,
                                              String table, String keyPrefix) {
        return this.databaseClient.sql("select id, tenant_id, metadata from " + table + " where metadata like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("metadata", String.class)})
                .all()
                .concatMap(row -> {
                    try {
                        JsonNode node = JSON.readTree(row[2]);
                        if (!(node instanceof ObjectNode object)) {
                            return Mono.<Void>empty();
                        }
                        String owner = row[1] == null || row[1].isBlank() ? SharedConstants.ADMIN_TENANT : row[1];
                        boolean changed = false;
                        for (String field : new ArrayList<>(object.propertyNames())) {
                            JsonNode value = object.get(field);
                            if (value == null || !value.isString() || !store.isSealed(value.asString())) {
                                continue;
                            }
                            String next = reseal(store, write, List.of(owner), keyPrefix + row[0] + ":metadata:" + field, value.asString(),
                                    table, row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        return update("update " + table + " set metadata = :next where id = :id and metadata = :old", table, row[0],
                                JSON.writeValueAsString(object), row[2], countDiff(object, row[2], store), resealed, failed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation: metadata of {} {} unreadable ({})", table, row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    private Flux<Void> location(TenantSecretStore store, Location location, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return this.databaseClient.sql("select " + location.idColumn() + " as id, " + location.owner() + " as owner, "
                        + location.column() + " as v from " + location.table() + " where " + location.column() + " like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("owner", String.class), row.get("v", String.class)})
                .all()
                .concatMap(row -> {
                    if (row[1] == null || row[1].isBlank()) {
                        return Mono.<Void>empty();
                    }
                    try {
                        String stored = location.jsonPath() == null ? row[2] : textAt(row[2], location.jsonPath());
                        if (stored == null || !store.isSealed(stored)) {
                            return Mono.<Void>empty();
                        }
                        String value = reseal(store, write, location.names().apply(row[1]), location.aad().apply(row), stored,
                                location.table(), row[0], byKid, failed);
                        if (value.equals(stored)) {
                            return Mono.<Void>empty();
                        }
                        // In a document, only the sealed text is replaced: a sealed value has nothing JSON escapes.
                        String next = location.jsonPath() == null ? value : row[2].replace('"' + stored + '"', '"' + value + '"');
                        if (next.equals(row[2])) {
                            throw new IllegalStateException("the sealed text is not found as stored");
                        }
                        return update("update " + location.table() + " set " + location.column() + " = :next where "
                                + location.idColumn() + " = :id and " + location.column() + " = :old", location.table(), row[0], next,
                                row[2], 1, resealed, failed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation: {} {} unreadable ({})", location.table(), row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    /** The text at {@code path} of a JSON document, or {@code null} if there is none. */
    private static String textAt(String document, String path) {
        JsonNode node = JSON.readTree(document);
        for (String field : path.split("\\.")) {
            node = node.path(field);
        }
        return node.isString() ? node.asString() : null;
    }

    /** The values of an add-on module, which reads and writes its own tables. One that cannot do it leaves the rotation incomplete. */
    private Flux<Void> module(TenantSecretStore store, SealedValueOwner module, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return Flux.defer(module::sealedValues)
                .onErrorResume(e -> {
                    failed[0]++;
                    log.error("Rotation: the sealed values of {} cannot be read ({})", module.getClass().getName(), e.getClass().getSimpleName());
                    return Flux.empty();
                })
                .filter(value -> store.isSealed(value.sealed()))
                .concatMap(value -> {
                    String next = reseal(store, write, List.of(value.tenantId()), value.key(), value.sealed(), "module", value.place(), byKid, failed);
                    if (next.equals(value.sealed())) {
                        return Mono.<Void>empty();
                    }
                    return Mono.defer(() -> module.replace(value, next))
                            .defaultIfEmpty(false)
                            .doOnNext(written -> {
                                if (written) {
                                    resealed[0]++;
                                } else {
                                    failed[0]++;
                                    log.warn("Rotation: module {} not written, to run again", value.place());
                                }
                            })
                            .then()
                            .onErrorResume(e -> {
                                failed[0]++;
                                log.error("Rotation: module {} not written ({})", value.place(), e.getClass().getSimpleName());
                                return Mono.empty();
                            });
                });
    }

    /** The value taken over (if {@code write}) and counted under the root it carries AFTER this pass. */
    private static String reseal(TenantSecretStore store, boolean write, List<String> names, String key, String stored,
                                 String table, String id, Map<String, Long> byKid, long[] failed) {
        String next = stored;
        if (write && store.needsResealing(stored)) {
            RuntimeException refused = null;
            for (String name : names) {
                try {
                    next = store.reseal(tenant(name), key, stored);
                    refused = null;
                    break;
                } catch (RuntimeException e) {
                    refused = e;
                }
            }
            if (refused != null) {
                failed[0]++;
                log.error("Rotation: {} {} ({}) not carried over ({})", table, id, key, refused.getClass().getSimpleName());
            }
        }
        String kid = store.keyIdOf(next);
        if (kid != null) {
            byKid.merge(kid, 1L, Long::sum);
        }
        return next;
    }

    private static long countDiff(ObjectNode next, String old, TenantSecretStore store) {
        JsonNode before = JSON.readTree(old);
        long count = 0;
        for (String field : next.propertyNames()) {
            JsonNode value = next.get(field);
            if (value != null && value.isString() && store.isSealed(value.asString())
                    && !value.equals(before.get(field))) {
                count++;
            }
        }
        return count;
    }

    private Mono<Void> update(String sql, String table, String id, String next, String old, long values, long[] resealed, long[] failed) {
        return this.databaseClient.sql(sql).bind("next", next).bind("id", id).bind("old", old)
                .fetch().rowsUpdated()
                .doOnNext(rows -> {
                    if (rows > 0) {
                        resealed[0] += values;
                    } else {
                        failed[0] += values;
                        log.warn("Rotation: {} {} changed while it was carried over, to run again", table, id);
                    }
                })
                .then();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }
}
