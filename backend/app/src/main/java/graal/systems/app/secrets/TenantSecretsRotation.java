package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.extension.SealedValueOwner;
import graal.systems.jdbc.cluster.LeaderElection;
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
 * </table>
 * A new sealed column MUST have its line here ({@code TenantSecretsRotationContextTest} walks through
 * all of them). The add-on modules hand over theirs themselves ({@link SealedValueOwner}, ADR 0130).
 *
 * <h2>Safety</h2>
 * <ul>
 *   <li>Each write is CONDITIONAL ({@code where <column> = :old}): a concurrent
 *       write wins, the value will be taken over on the next pass; replaying has no effect.</li>
 *   <li>An unreadable value (unknown root, corrupted value) does not stop the rotation: it is
 *       counted as {@code failed} and named (table, row) in the log — never its value.</li>
 *   <li>Once per process, when this replica takes the LEAD (same election as run monitoring), and
 *       only if {@code graal.secrets.rotation.on-startup} ({@code true} by default).</li>
 * </ul>
 */
@Slf4j
@Component
public class TenantSecretsRotation {

    /** A column that carries a sealed value: {@code null} for {@code jsonField} = the column itself. */
    record Location(String table, String column, String jsonField, Function<String[], String> aad) {
    }

    /** idRow = {id, tenant_id}. */
    static final List<Location> LOCATIONS = List.of(
            new Location("s_iam.identity_provider", "client_secret", null, row -> "identity-provider:" + row[0] + ":client_secret"),
            new Location("s_iam.identity", "secret", null, row -> "identity:" + row[0]),
            new Location("s_system.secret", "data", null, row -> "secret/" + row[0]),
            new Location("s_system.infrastructure", "target", "kubeconfig", row -> "kubeconfig:infrastructure:" + row[0]),
            new Location("s_system.device", "target", "kubeconfig", row -> "kubeconfig:device:" + row[0]),
            // ADR 0095: the credentials of a tenant's external vault (id = tenant_id).
            new Location("s_system.secret_store", "credentials", null, row -> "secret-store:" + row[1] + ":credentials"));

    /** The outcome of a pass (or of a state, without writing). */
    public record Report(String currentKeyId, List<String> knownKeyIds, Map<String, Long> valuesByKeyId,
                         long resealed, long failed, boolean complete) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> stores;
    private final ObjectProvider<LeaderElection> leaderElection;
    private final ObjectProvider<SealedValueOwner> modules;
    private final boolean onStartup;
    private final AtomicBoolean running = new AtomicBoolean();

    public TenantSecretsRotation(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> stores,
                                 ObjectProvider<LeaderElection> leaderElection, ObjectProvider<SealedValueOwner> modules,
                                 @Value("${graal.secrets.rotation.on-startup:true}") boolean onStartup) {
        this.databaseClient = databaseClient;
        this.stores = stores;
        this.leaderElection = leaderElection;
        this.modules = modules;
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
                .flatMap(leader -> rotate())
                .subscribe(
                        report -> {
                            if (report.resealed() > 0 || report.failed() > 0) {
                                log.info("Tenant vault: {} value(s) re-sealed under root {}, {} unreadable; remaining per root: {}",
                                        report.resealed(), report.currentKeyId(), report.failed(), report.valuesByKeyId());
                            }
                        },
                        error -> log.error("Tenant vault rotation interrupted ({})", error.getClass().getSimpleName()));
    }

    /** The state without writing anything: how many values carry each root. */
    public Mono<Report> status() {
        return pass(false);
    }

    /** Takes over all the values that are not under the current root, then returns the state. */
    public Mono<Report> rotate() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.error(new IllegalStateException("a rotation is already in progress on this replica"));
        }
        return pass(true).doFinally(signal -> this.running.set(false));
    }

    private Mono<Report> pass(boolean write) {
        TenantSecretStore store = this.stores.getIfAvailable();
        if (store == null) {
            return Mono.just(new Report(null, List.of(), Map.of(), 0, 0, true));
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
        return work.then(Mono.fromCallable(() -> {
            String current = store instanceof graal.systems.vault.RoutingTenantSecretStore routing ? routing.currentKeyId() : null;
            List<String> known = new ArrayList<>(byKid.keySet());
            boolean complete = current != null && byKid.keySet().stream().allMatch(current::equals) && failed[0] == 0;
            return new Report(current, known, Map.copyOf(byKid), resealed[0], failed[0], complete);
        }));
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
                            String next = reseal(store, write, tenant(row[0]), field, value.asString(), "s_tenant.tenant", row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        String json = JSON.writeValueAsString(object);
                        return update("update s_tenant.tenant set metadata = :next where id = :id and metadata = :old", row[0], json, row[1],
                                countDiff(object, row[1], store), resealed);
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
     * infrastructure (without a tenant) is sealed under {@link graal.systems.core.SharedConstants#ADMIN_TENANT}.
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
                        Tenant owner = tenant(row[1] == null || row[1].isBlank() ? graal.systems.core.SharedConstants.ADMIN_TENANT : row[1]);
                        boolean changed = false;
                        for (String field : new ArrayList<>(object.propertyNames())) {
                            JsonNode value = object.get(field);
                            if (value == null || !value.isString() || !store.isSealed(value.asString())) {
                                continue;
                            }
                            String next = reseal(store, write, owner, keyPrefix + row[0] + ":metadata:" + field, value.asString(),
                                    table, row[0], byKid, failed);
                            if (!next.equals(value.asString())) {
                                object.put(field, next);
                                changed = true;
                            }
                        }
                        if (!changed) {
                            return Mono.<Void>empty();
                        }
                        return update("update " + table + " set metadata = :next where id = :id and metadata = :old", row[0],
                                JSON.writeValueAsString(object), row[2], countDiff(object, row[2], store), resealed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation: metadata of {} {} unreadable ({})", table, row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
    }

    private Flux<Void> location(TenantSecretStore store, Location location, boolean write, Map<String, Long> byKid, long[] resealed, long[] failed) {
        return this.databaseClient.sql("select id, tenant_id, " + location.column() + " as v from " + location.table()
                        + " where " + location.column() + " like '%enc:v%'")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("v", String.class)})
                .all()
                .concatMap(row -> {
                    if (row[1] == null || row[1].isBlank()) {
                        return Mono.<Void>empty();
                    }
                    try {
                        String key = location.aad().apply(row);
                        String next;
                        if (location.jsonField() == null) {
                            if (!store.isSealed(row[2])) {
                                return Mono.<Void>empty();
                            }
                            next = reseal(store, write, tenant(row[1]), key, row[2], location.table(), row[0], byKid, failed);
                        } else {
                            JsonNode node = JSON.readTree(row[2]);
                            if (!(node instanceof ObjectNode object) || !object.path(location.jsonField()).isString()
                                    || !store.isSealed(object.get(location.jsonField()).asString())) {
                                return Mono.<Void>empty();
                            }
                            String stored = object.get(location.jsonField()).asString();
                            String value = reseal(store, write, tenant(row[1]), key, stored, location.table(), row[0], byKid, failed);
                            if (value.equals(stored)) {
                                return Mono.<Void>empty();
                            }
                            object.put(location.jsonField(), value);
                            next = JSON.writeValueAsString(object);
                        }
                        if (next.equals(row[2])) {
                            return Mono.<Void>empty();
                        }
                        return update("update " + location.table() + " set " + location.column() + " = :next where id = :id and "
                                + location.column() + " = :old", row[0], next, row[2], 1, resealed);
                    } catch (RuntimeException e) {
                        failed[0]++;
                        log.error("Rotation: {} {} unreadable ({})", location.table(), row[0], e.getClass().getSimpleName());
                        return Mono.<Void>empty();
                    }
                });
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
                    String next = reseal(store, write, tenant(value.tenantId()), value.key(), value.sealed(), "module", value.place(), byKid, failed);
                    if (next.equals(value.sealed())) {
                        return Mono.<Void>empty();
                    }
                    return Mono.defer(() -> module.replace(value, next)).filter(Boolean::booleanValue).doOnNext(done -> resealed[0]++).then()
                            .onErrorResume(e -> {
                                failed[0]++;
                                log.error("Rotation: module {} not written ({})", value.place(), e.getClass().getSimpleName());
                                return Mono.empty();
                            });
                });
    }

    /** The value taken over (if {@code write}) and counted under the root it carries AFTER this pass. */
    private static String reseal(TenantSecretStore store, boolean write, Tenant tenant, String key, String stored,
                                 String table, String id, Map<String, Long> byKid, long[] failed) {
        String next = stored;
        if (write && store.needsResealing(stored)) {
            try {
                next = store.reseal(tenant, key, stored);
            } catch (RuntimeException e) {
                failed[0]++;
                log.error("Rotation: {} {} ({}) not carried over ({})", table, id, key, e.getClass().getSimpleName());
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

    private Mono<Void> update(String sql, String id, String next, String old, long values, long[] resealed) {
        return this.databaseClient.sql(sql).bind("next", next).bind("id", id).bind("old", old)
                .fetch().rowsUpdated()
                .doOnNext(rows -> {
                    if (rows > 0) {
                        resealed[0] += values;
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
