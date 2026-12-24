package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcInfrastructureRepositoryAdapterImpl implements InfrastructureRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Infrastructure> infrastructureMapper = (row, meta) -> {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(row.get("id", String.class));
        infrastructure.setName(row.get("name", String.class));
        infrastructure.setDescription(row.get("description", String.class));
        infrastructure.setLatitude(row.get("latitude", BigDecimal.class));
        infrastructure.setLongitude(row.get("longitude", BigDecimal.class));
        infrastructure.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        infrastructure.setCountry(row.get("country", String.class));
        infrastructure.setLocation(row.get("location", String.class));
        infrastructure.setType(row.get("type", String.class));
        infrastructure.setTarget(JsonUtils.parseJson(getObjectMapper(), KubeconfigSealing.open(tenantSecretStore(), getObjectMapper(), row.get("tenant_id", String.class), "infrastructure", row.get("id", String.class), row.get("target", String.class)), new TypeReference<>() {
        }));
        infrastructure.setUpdated(row.get("updated", Instant.class));
        infrastructure.setCreated(row.get("created", Instant.class));
        infrastructure.setAllowedInstanceTypes(JsonUtils.parseJson(getObjectMapper(), row.get("allowed_instance_types", String.class), new TypeReference<>() {
        }));
        // 2026-10-30: keys named like a secret are sealed in the database, opened here (InfrastructureMetadataSecrets).
        infrastructure.setMetadata(InfrastructureMetadataSecrets.open(tenantSecretStore(), row.get("tenant_id", String.class), row.get("id", String.class),
                JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
                })));
        infrastructure.setLocked(row.get("locked", Boolean.class));
        // 2026-10-24: a missing column (read from before the migration) counts as "trusted", like its default.
        Boolean trusted = meta.contains("trusted") ? row.get("trusted", Boolean.class) : null;
        infrastructure.setTrusted(trusted == null || trusted);
        if (infrastructure.getTarget() instanceof graal.systems.core.KubernetesTarget kubernetes) {
            // The client of an untrusted target replays the address policy and pins the IP (DefaultKubernetesClientFactory).
            kubernetes.setUntrusted(!infrastructure.isTrusted());
        }
        return infrastructure;
    };

    private final DatabaseClient databaseClient;
    /** The tenants' vault: seals the kubeconfig of {@code target} (debt 39). Absent if its module is turned off. */
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.core.adapter.TenantSecretStore> tenantSecretStoreProvider;

    private graal.systems.core.adapter.TenantSecretStore tenantSecretStore() {
        return this.tenantSecretStoreProvider.getIfAvailable();
    }

    /** The metadata as it goes to the database: secret keys sealed (creation and PATCH, 2026-10-30). */
    private graal.systems.core.Metadata metadataForStorage(Tenant tenant, Infrastructure infrastructure) {
        return InfrastructureMetadataSecrets.forStorage(tenantSecretStore(), tenant != null ? tenant.getId() : null,
                infrastructure.getId(), infrastructure.getMetadata());
    }
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    /**
     * ⚠️ THIS UPDATE ONLY WROTE 8 OF THE 16 COLUMNS THAT CREATION SETS.
     *
     * <p>{@code location}, {@code country}, {@code labels} and — the costliest —
     * {@code target}, that is the connection mode and the kubeconfig, were missing. And the {@code then()}
     * followed by {@code thenReturn(infrastructure)} returned the <strong>in-memory</strong> object:
     * the caller therefore received <strong>200 with the value they had just asked for</strong>, and the
     * database kept the old one. Measured on 2026-09-27, on the same resource:</p>
     *
     * <pre>
     * PATCH /infrastructures/{id}  replace /description  -> 200 "PROBE"  then GET -> "PROBE"   ✔
     * PATCH /infrastructures/{id}  replace /location     -> 200 "PROBE"  then GET -> the old one ✘
     * PATCH /infrastructures/{id}  replace /target/…     -> 200 patched  then GET -> the old one ✘
     * </pre>
     *
     * <p>This is the most misleading member of the debt 29 family of {@code backend/CLAUDE.md}
     * (a success code for an operation that did not happen), because the response
     * <strong>displays</strong> the value one believes was written. And it is not generic: the
     * same probe on {@code PATCH /projects/{id}} persists correctly — it really was this
     * query, not the JSON Patch infrastructure in general.</p>
     *
     * <p>Consequence experienced: {@code dev/k3d/platform/up.sh} advises to "recreate the infrastructure"
     * of the seed when the ServiceAccount changes, and the only way that works is {@code DELETE} then
     * {@code POST} — a PATCH of the kubeconfig wrote nothing while saying it had.</p>
     *
     * <p>{@code id}, {@code tenant_id}, {@code type} and {@code created} stay out of the
     * update, on purpose: they are the identity and the ownership scope of the row.</p>
     */
    public Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        String sql = """
                update s_system.infrastructure set 
                name = :name,
                description = :description, 
                latitude = :latitude, 
                longitude = :longitude, 
                location = :location,
                country = :country,
                labels = :labels,
                target = :target,
                metadata = :metadata,
                updated = :updated,
                allowed_instance_types = :allowed_instance_types,
                locked = :locked,
                trusted = :trusted,
                cluster_fingerprint = :cluster_fingerprint
                where\s""" + writeScope(tenant) + """
                 and id = :id
                """;
        org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("name", fromOrEmpty(infrastructure.getName(), String.class))
                .bind("description", fromOrEmpty(infrastructure.getDescription(), String.class))
                .bind("latitude", fromOrEmpty(infrastructure.getLatitude(), BigDecimal.class))
                .bind("longitude", fromOrEmpty(infrastructure.getLongitude(), BigDecimal.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, metadataForStorage(tenant, infrastructure), new TypeReference<>() {
                }), String.class))
                .bind("updated", infrastructure.getUpdated())
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .bind("locked", infrastructure.isLocked())
                .bind("trusted", infrastructure.isTrusted())
                // Security review of #954, minor 2: cluster fingerprint, recomputed at EVERY write (target in plaintext here).
                .bind("cluster_fingerprint", fromOrEmpty(graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget()), String.class))
                .bind("location", fromOrEmpty(infrastructure.getLocation(), String.class))
                .bind("country", fromOrEmpty(infrastructure.getCountry(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "infrastructure", infrastructure.getId(), JsonUtils.toJson(this.objectMapper, infrastructure.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("id", infrastructure.getId());
        if (tenant != null) {
            spec = spec.bind("tenant_id", tenant.getId());
        }
        return spec
                // ⚠️ WE COUNT THE ROWS. The previous `then().thenReturn(infrastructure)` returned
                // the object even when the `where` found nothing — so 200 on another tenant's
                // infrastructure, with the body that had been sent. An empty Mono here gives a
                // clean 404 INFRASTRUCTURE_NOT_FOUND: the `switchIfEmpty` already exists in
                // `InfrastructureHandler.updateInfrastructure`.
                .fetch()
                .rowsUpdated()
                .flatMap(lines -> lines > 0 ? Mono.just(infrastructure) : Mono.empty())
                ;
    }

    @Override
    public Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return this.databaseClient
                .sql("""
                        insert into s_system.infrastructure (
                            id,
                            tenant_id,
                            type,
                            name,
                            description,
                            latitude, 
                            longitude, 
                            location,
                            country,
                            labels,
                            target,
                            created, 
                            updated,
                            metadata,
                            allowed_instance_types,
                            locked,
                            trusted,
                            cluster_fingerprint
                        ) values (
                            :id,
                            :tenant_id,
                            :type,
                            :name, 
                            :description,
                            :latitude, 
                            :longitude, 
                            :location,
                            :country,
                            :labels,
                            :target,
                            :created, 
                            :updated,
                            :metadata,
                            :allowed_instance_types,
                            :locked,
                            :trusted,
                            :cluster_fingerprint
                        )
                        """)
                .bind("id", infrastructure.getId())
                .bind("tenant_id", fromOrEmpty(tenant != null ? tenant.getId(): null, String.class))
                .bind("type", fromOrEmpty(infrastructure.getType(), String.class))
                .bind("name", fromOrEmpty(infrastructure.getName(), String.class))
                .bind("description", fromOrEmpty(infrastructure.getDescription(), String.class))
                .bind("latitude", fromOrEmpty(infrastructure.getLatitude(), BigDecimal.class))
                .bind("longitude", fromOrEmpty(infrastructure.getLongitude(), BigDecimal.class))
                // FIFTH occurrence of the same mistake in this repository (after tenant.sku,
                // tenant.type, job.identity_id and jobrun.name): `bind(name, null)` is NOT a
                // NULL binding, the R2DBC driver throws
                //   IllegalArgumentException: Value for parameter country must not be null.
                // Measured on 2026-09-26: POST /api/v1/infrastructures without `country` -> anonymous
                // 500, although the contract makes this field mandatory nowhere.
                // An optional field is written as NULL; it does not bring the request down.
                .bind("country", fromOrEmpty(infrastructure.getCountry(), String.class))
                .bind("location", fromOrEmpty(infrastructure.getLocation(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "infrastructure", infrastructure.getId(), JsonUtils.toJson(this.objectMapper, infrastructure.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("created", infrastructure.getCreated())
                .bind("updated", infrastructure.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, metadataForStorage(tenant, infrastructure), new TypeReference<>() {
                }), String.class))
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .bind("locked", infrastructure.isLocked())
                .bind("trusted", infrastructure.isTrusted())
                .bind("cluster_fingerprint", fromOrEmpty(graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget()), String.class))
                .then()
                .thenReturn(infrastructure);
    }

    /**
     * The deletion applies to the write scope ({@link #writeScope}), and says whether a row went
     * away: {@code false} becomes a clean 404 rather than a silent 202.
     *
     * <p>History: on 2026-09-26, {@code DELETE} of a global infrastructure returned 202 without deleting
     * anything (read scope wider than write scope). The fix at the time had widened deletion
     * to global ones — for a tenant too, so a Tenant Administrator deleted the platform's
     * infrastructure. On 2026-10-03, writing a global one is reserved to the platform
     * administrator ({@code InfrastructureManager}), and a tenant targeting it gets a 404.</p>
     */
    @Override
    public Mono<Boolean> deleteInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("delete from s_system.infrastructure where " + writeScope(tenant) + " and id = :id")
                .bind("id", infrastructure.getId());
        if (tenant != null) {
            spec = spec.bind("tenant_id", tenant.getId());
        }
        return spec.fetch().rowsUpdated().map(rows -> rows > 0);
    }

    /**
     * The WRITE scope (2026-10-03, sweep of silent writes). Reads see the tenant's
     * infrastructures AND the global ones (a tenant launches its jobs on a platform
     * infrastructure); writes do not. Before, update and delete also accepted global ones for
     * a tenant: a Tenant Administrator modified or deleted the PLATFORM's infrastructure
     * (measured by WritesAreRealTest: 200 and 202, written). With a tenant: its private rows
     * only; without a tenant (platform administrator): global ones only.
     */
    static String writeScope(Tenant tenant) {
        return tenant != null
                ? "(tenant_id = :tenant_id and type = 'private')"
                : "coalesce(trim(tenant_id), '') = ''";
    }

    /** The owner: the row's {@code tenant_id}, empty string for a global one, empty if absent. */
    @Override
    public Mono<String> findOwnerTenantId(String id) {
        return this.databaseClient
                .sql("select coalesce(trim(tenant_id), '') as owner from s_system.infrastructure where id = :id")
                .bind("id", id)
                .map((row, metadata) -> row.get("owner", String.class))
                .one();
    }

    @Override
    public Mono<Long> countWorkloads(String id) {
        return this.databaseClient
                .sql("""
                        select (select count(*) from s_system.workspace where infrastructure_id = :id)
                             + (select count(*) from s_system.endpoint where infrastructure_id = :id)
                             + (select count(*) from s_system.stream where infrastructure_id = :id)
                             + (select count(*) from s_system.datawarehouse where infrastructure_id = :id) as n
                        """)
                .bind("id", id)
                .map((row, metadata) -> row.get("n", Long.class))
                .one();
    }

    /** A row read for {@link #namespaceSharing}: never the kubeconfig, only the plain namespace and fingerprint. */
    private record NamespaceRow(String id, String owner, String namespace, String fingerprint) {
    }

    @Override
    public Mono<graal.systems.system.KerberosClusterSecrets.NamespaceSharing> namespaceSharing(Infrastructure infrastructure, String namespace) {
        // Read in Java, not with `cast(target as jsonb)`: a row with an unreadable `target` would fail the whole query.
        // Only
        // the `namespace` field, in plaintext, is read; the kubeconfig (sealed) is never opened here. Security review
        // of #954, minor 2: the (cluster, namespace) pair, cluster compared by `cluster_fingerprint` (set at every
        // write;
        // absent from a row never rewritten since the column = same cluster, to be safe).
        String computed = graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget());
        return this.databaseClient
                .sql("select id, coalesce(trim(tenant_id), '') as owner, target, cluster_fingerprint from s_system.infrastructure where target is not null")
                .map((row, metadata) -> new NamespaceRow(row.get("id", String.class), row.get("owner", String.class),
                        namespaceOf(String.valueOf(row.get("target", String.class))), row.get("cluster_fingerprint", String.class)))
                .all()
                .collectList()
                .map(rows -> {
                    NamespaceRow self = rows.stream().filter(r -> infrastructure.getId().equals(r.id())).findFirst().orElse(null);
                    String own = computed != null ? computed : self == null ? null : self.fingerprint();
                    String owner = self == null ? "" : self.owner();
                    long same = 0;
                    long others = 0;
                    for (NamespaceRow r : rows) {
                        if (r.id().equals(infrastructure.getId()) || !namespace.equals(r.namespace())
                                || !graal.systems.system.KerberosClusterSecrets.sameCluster(own, r.fingerprint())) {
                            continue;
                        }
                        if (!owner.isEmpty() && owner.equals(r.owner())) {
                            same++;
                        } else {
                            others++;
                        }
                    }
                    return new graal.systems.system.KerberosClusterSecrets.NamespaceSharing(same, others);
                });
    }

    /** The plaintext {@code namespace} of a JSON {@code target}, or {@code null} (empty, unreadable). */
    String namespaceOf(String target) {
        try {
            tools.jackson.databind.JsonNode node = this.objectMapper.readTree(target);
            tools.jackson.databind.JsonNode ns = node == null ? null : node.get("namespace");
            String value = ns == null || !ns.isString() ? null : ns.asString().trim();
            return value == null || value.isEmpty() ? null : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public Flux<Infrastructure> findInfrastructures(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure where (tenant_id = :tenant_id and type = 'private') or coalesce(trim(tenant_id), '') = ''")
                .bind("tenant_id", tenant.getId())
                .map(this.infrastructureMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure where ((tenant_id = :tenant_id and type = 'private') or coalesce(trim(tenant_id), '') = '') and id = :id")
                .bind("tenant_id", fromOrEmpty(tenant != null ? tenant.getId(): null, String.class))
                .bind("id", id)
                .map(this.infrastructureMapper)
                .one();
    }
}
