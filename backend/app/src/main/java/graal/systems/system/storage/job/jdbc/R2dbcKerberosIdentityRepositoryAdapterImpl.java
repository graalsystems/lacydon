package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosRealm;
import graal.systems.system.adapter.KerberosIdentityRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Voir {@link KerberosIdentityRepositoryAdapter} ; tables du changelog {@code job-updates-2026-11-25-kerberos-identities}.
 * Les listes (KDC, types de chiffrement, {@code domain_realm}) sont rangées jointes par des virgules et {@code capaths} en
 * {@code CIBLE=INTERMÉDIAIRE} joints par des virgules : leurs éléments VALIDÉS ({@code KerberosIdentityManager}) ne
 * portent ni virgule ni signe égal.
 */
@Service
public class R2dbcKerberosIdentityRepositoryAdapterImpl implements KerberosIdentityRepositoryAdapter {

    private static final String REALM_COLUMNS = "id, tenant_id, name, kdcs, enctypes, domain_realm, capaths, ticket_lifetime,"
            + " renew_lifetime, description, owner, created, updated";
    private static final String IDENTITY_COLUMNS = "id, tenant_id, project_id, name, principal, realm_id, source, secret_id,"
            + " infrastructure_id, secret_name, secret_key, content, kvno, enctypes_observed, kvno_observed_at, expires_at, owner,"
            + " created, updated";

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcKerberosIdentityRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static List<String> split(String value) {
        return value == null || value.isBlank() ? null : List.of(value.split(","));
    }

    static String join(List<String> values) {
        return values == null || values.isEmpty() ? null : String.join(",", values);
    }

    static Map<String, String> pairs(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : value.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return out.isEmpty() ? null : out;
    }

    static String pairs(Map<String, String> value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return String.join(",", value.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
    }

    static KerberosRealm realm(Row row) {
        KerberosRealm r = new KerberosRealm();
        r.setId(row.get("id", String.class));
        r.setTenantId(row.get("tenant_id", String.class));
        r.setName(row.get("name", String.class));
        r.setKdcs(split(row.get("kdcs", String.class)));
        r.setEnctypes(split(row.get("enctypes", String.class)));
        r.setDomainRealm(split(row.get("domain_realm", String.class)));
        r.setCapaths(pairs(row.get("capaths", String.class)));
        r.setTicketLifetime(row.get("ticket_lifetime", Integer.class));
        r.setRenewLifetime(row.get("renew_lifetime", Integer.class));
        r.setDescription(row.get("description", String.class));
        r.setOwner(row.get("owner", String.class));
        r.setCreated(instant(row, "created"));
        r.setUpdated(instant(row, "updated"));
        return r;
    }

    static KerberosIdentity identity(Row row) {
        KerberosIdentity i = new KerberosIdentity();
        i.setId(row.get("id", String.class));
        i.setTenantId(row.get("tenant_id", String.class));
        i.setProjectId(row.get("project_id", String.class));
        i.setName(row.get("name", String.class));
        i.setPrincipal(row.get("principal", String.class));
        i.setRealmId(row.get("realm_id", String.class));
        i.setSource(row.get("source", String.class));
        i.setSecretId(row.get("secret_id", String.class));
        i.setInfrastructureId(row.get("infrastructure_id", String.class));
        i.setSecretName(row.get("secret_name", String.class));
        i.setSecretKey(row.get("secret_key", String.class));
        i.setContent(row.get("content", String.class));
        i.setKvno(row.get("kvno", Integer.class));
        i.setEnctypesObserved(split(row.get("enctypes_observed", String.class)));
        i.setKvnoObservedAt(instant(row, "kvno_observed_at"));
        i.setExpiresAt(instant(row, "expires_at"));
        i.setOwner(row.get("owner", String.class));
        i.setCreated(instant(row, "created"));
        i.setUpdated(instant(row, "updated"));
        return i;
    }

    // --- realms ------------------------------------------------------------------------------------------------------

    @Override
    public Flux<KerberosRealm> findRealms(String tenantId) {
        return this.databaseClient.sql("select " + REALM_COLUMNS + " from s_system.kerberos_realm where tenant_id = :tenant_id order by name, id")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> realm(row))
                .all();
    }

    @Override
    public Mono<KerberosRealm> findRealm(String tenantId, String realmId) {
        return this.databaseClient.sql("select " + REALM_COLUMNS + " from s_system.kerberos_realm where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", realmId)
                .map((row, meta) -> realm(row))
                .one();
    }

    @Override
    public Mono<KerberosRealm> findRealmByName(String tenantId, String name) {
        return this.databaseClient.sql("select " + REALM_COLUMNS + " from s_system.kerberos_realm where tenant_id = :tenant_id and name = :name")
                .bind("tenant_id", tenantId)
                .bind("name", name)
                .map((row, meta) -> realm(row))
                .one();
    }

    private static DatabaseClient.GenericExecuteSpec bindRealm(DatabaseClient.GenericExecuteSpec spec, KerberosRealm r) {
        return spec
                .bind("id", r.getId())
                .bind("tenant_id", r.getTenantId())
                .bind("kdcs", join(r.getKdcs()))
                .bind("enctypes", fromOrEmpty(join(r.getEnctypes()), String.class))
                .bind("domain_realm", fromOrEmpty(join(r.getDomainRealm()), String.class))
                .bind("capaths", fromOrEmpty(pairs(r.getCapaths()), String.class))
                .bind("ticket_lifetime", fromOrEmpty(r.getTicketLifetime(), Integer.class))
                .bind("renew_lifetime", fromOrEmpty(r.getRenewLifetime(), Integer.class))
                .bind("description", fromOrEmpty(r.getDescription(), String.class))
                .bind("updated", utc(r.getUpdated()));
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public Mono<KerberosRealm> createRealm(KerberosRealm realm) {
        // Revue de #941, écart n° 1 : la clé unique tient chaque table, ce verrou tient l'unicité CROISÉE (realm déclaré /
        // realm du KDC géré) sous concurrence — le même que createKdc, relâché au COMMIT, après l'insertion.
        return lockRealmNames(this.databaseClient, realm.getTenantId())
                .then(Mono.defer(() -> bindRealm(this.databaseClient.sql("insert into s_system.kerberos_realm (" + REALM_COLUMNS + ")"
                                + " select :id, :tenant_id, :name, :kdcs, :enctypes, :domain_realm, :capaths, :ticket_lifetime, :renew_lifetime,"
                                + " :description, :owner, :created, :updated where not exists (select 1 from s_system.kerberos_kdc"
                                + " where tenant_id = :tenant_id and realm = :name)"), realm)
                        .bind("name", realm.getName())
                        .bind("owner", fromOrEmpty(realm.getOwner(), String.class))
                        .bind("created", utc(realm.getCreated()))
                        .fetch().rowsUpdated()))
                .flatMap(rows -> rows != null && rows > 0 ? Mono.just(realm) : Mono.error(new RealmNameTaken(realm.getName())));
    }

    /** {@code pg_advisory_xact_lock} des noms de realm du locataire ({@link KerberosIdentityRepositoryAdapter#realmNamesLock}). */
    static Mono<Void> lockRealmNames(DatabaseClient client, String tenantId) {
        return client.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", KerberosIdentityRepositoryAdapter.realmNamesLock(tenantId))
                .map((row, meta) -> 1)
                .one()
                .then();
    }

    @Override
    public Mono<KerberosRealm> updateRealm(KerberosRealm realm) {
        return bindRealm(this.databaseClient.sql("update s_system.kerberos_realm set kdcs = :kdcs, enctypes = :enctypes,"
                        + " domain_realm = :domain_realm, capaths = :capaths, ticket_lifetime = :ticket_lifetime,"
                        + " renew_lifetime = :renew_lifetime, description = :description, updated = :updated"
                        + " where tenant_id = :tenant_id and id = :id"), realm)
                .fetch().rowsUpdated()
                .flatMap(rows -> rows != null && rows > 0 ? Mono.just(realm) : Mono.empty());
    }

    @Override
    public Mono<Boolean> deleteRealm(String tenantId, String realmId) {
        return this.databaseClient.sql("delete from s_system.kerberos_realm where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", realmId)
                .fetch().rowsUpdated()
                .map(rows -> rows != null && rows > 0);
    }

    @Override
    public Mono<Long> countIdentitiesOfRealm(String tenantId, String realmId) {
        return this.databaseClient.sql("select count(*) as n from s_system.kerberos_identity where tenant_id = :tenant_id and realm_id = :realm_id")
                .bind("tenant_id", tenantId)
                .bind("realm_id", realmId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .defaultIfEmpty(0L);
    }

    @Override
    public Flux<KerberosIdentity> findIdentitiesOfRealm(String tenantId, String realmId) {
        return this.databaseClient.sql("select " + IDENTITY_COLUMNS + " from s_system.kerberos_identity"
                        + " where tenant_id = :tenant_id and realm_id = :realm_id order by id")
                .bind("tenant_id", tenantId)
                .bind("realm_id", realmId)
                .map((row, meta) -> identity(row))
                .all();
    }

    // --- identities ----------------------------------------------------------------------------------------------------

    @Override
    public Flux<KerberosIdentity> findIdentities(String tenantId, String projectId) {
        return this.databaseClient.sql("select " + IDENTITY_COLUMNS + " from s_system.kerberos_identity"
                        + " where tenant_id = :tenant_id and project_id = :project_id order by name, id")
                .bind("tenant_id", tenantId)
                .bind("project_id", projectId)
                .map((row, meta) -> identity(row))
                .all();
    }

    @Override
    public Mono<KerberosIdentity> findIdentity(String tenantId, String projectId, String identityId) {
        return this.databaseClient.sql("select " + IDENTITY_COLUMNS + " from s_system.kerberos_identity"
                        + " where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("project_id", projectId)
                .bind("id", identityId)
                .map((row, meta) -> identity(row))
                .one();
    }

    @Override
    public Mono<KerberosIdentity> findIdentityInTenant(String tenantId, String identityId) {
        return this.databaseClient.sql("select " + IDENTITY_COLUMNS + " from s_system.kerberos_identity where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", identityId)
                .map((row, meta) -> identity(row))
                .one();
    }

    private static DatabaseClient.GenericExecuteSpec bindIdentity(DatabaseClient.GenericExecuteSpec spec, KerberosIdentity i) {
        return spec
                .bind("id", i.getId())
                .bind("tenant_id", i.getTenantId())
                .bind("project_id", i.getProjectId())
                .bind("name", i.getName())
                .bind("principal", fromOrEmpty(i.getPrincipal(), String.class))
                .bind("realm_id", fromOrEmpty(i.getRealmId(), String.class))
                .bind("source", i.getSource())
                .bind("secret_id", fromOrEmpty(i.getSecretId(), String.class))
                .bind("infrastructure_id", fromOrEmpty(i.getInfrastructureId(), String.class))
                .bind("secret_name", fromOrEmpty(i.getSecretName(), String.class))
                .bind("secret_key", fromOrEmpty(i.getSecretKey(), String.class))
                .bind("content", fromOrEmpty(i.getContent(), String.class))
                .bind("kvno", fromOrEmpty(i.getKvno(), Integer.class))
                .bind("enctypes_observed", fromOrEmpty(join(i.getEnctypesObserved()), String.class))
                .bind("kvno_observed_at", fromOrEmpty(utc(i.getKvnoObservedAt()), OffsetDateTime.class))
                .bind("expires_at", fromOrEmpty(utc(i.getExpiresAt()), OffsetDateTime.class))
                .bind("updated", utc(i.getUpdated()));
    }

    @Override
    public Mono<KerberosIdentity> createIdentity(KerberosIdentity identity) {
        return bindIdentity(this.databaseClient.sql("insert into s_system.kerberos_identity (" + IDENTITY_COLUMNS + ") values (:id,"
                        + " :tenant_id, :project_id, :name, :principal, :realm_id, :source, :secret_id, :infrastructure_id, :secret_name,"
                        + " :secret_key, :content, :kvno, :enctypes_observed, :kvno_observed_at, :expires_at, :owner, :created, :updated)"), identity)
                .bind("owner", fromOrEmpty(identity.getOwner(), String.class))
                .bind("created", utc(identity.getCreated()))
                .then()
                .thenReturn(identity);
    }

    @Override
    public Mono<KerberosIdentity> updateIdentity(KerberosIdentity identity) {
        return bindIdentity(this.databaseClient.sql("update s_system.kerberos_identity set name = :name, principal = :principal,"
                        + " realm_id = :realm_id, source = :source, secret_id = :secret_id, infrastructure_id = :infrastructure_id,"
                        + " secret_name = :secret_name, secret_key = :secret_key, content = :content, kvno = :kvno,"
                        + " enctypes_observed = :enctypes_observed, kvno_observed_at = :kvno_observed_at, expires_at = :expires_at,"
                        + " updated = :updated where tenant_id = :tenant_id and project_id = :project_id and id = :id"), identity)
                .fetch().rowsUpdated()
                .flatMap(rows -> rows != null && rows > 0 ? Mono.just(identity) : Mono.empty());
    }

    @Override
    public Mono<Boolean> deleteIdentity(String tenantId, String projectId, String identityId) {
        return this.databaseClient.sql("delete from s_system.kerberos_identity where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("project_id", projectId)
                .bind("id", identityId)
                .fetch().rowsUpdated()
                .map(rows -> rows != null && rows > 0);
    }

    @Override
    public Mono<Long> countConnectionsOfIdentity(String tenantId, String identityId) {
        return this.databaseClient.sql("select count(*) as n from s_system.data_connection where tenant_id = :tenant_id and kerberos_identity_id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", identityId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .defaultIfEmpty(0L);
    }

    @Override
    public Mono<Boolean> recordObservation(String tenantId, String identityId, int kvno, List<String> enctypes, Instant at) {
        return this.databaseClient.sql("update s_system.kerberos_identity set kvno = :kvno, enctypes_observed = :enctypes_observed,"
                        + " kvno_observed_at = :at where tenant_id = :tenant_id and id = :id and source = 'keytab'")
                .bind("kvno", kvno)
                .bind("enctypes_observed", fromOrEmpty(join(enctypes), String.class))
                .bind("at", utc(at))
                .bind("tenant_id", tenantId)
                .bind("id", identityId)
                .fetch().rowsUpdated()
                .map(rows -> rows != null && rows > 0);
    }

    @Override
    public Mono<Long> purgeTenantIdentities(String tenantId) {
        return this.databaseClient.sql("update s_system.data_connection set kerberos_identity_id = null"
                        + " where tenant_id = :tenant_id and kerberos_identity_id is not null")
                .bind("tenant_id", tenantId)
                .fetch().rowsUpdated()
                .then(this.databaseClient.sql("delete from s_system.kerberos_identity where tenant_id = :tenant_id")
                        .bind("tenant_id", tenantId)
                        .fetch().rowsUpdated());
    }

    @Override
    public Mono<Long> purgeProject(String tenantId, String projectId) {
        return this.databaseClient.sql("update s_system.data_connection set kerberos_identity_id = null"
                        + " where tenant_id = :tenant_id and project_id = :project_id and kerberos_identity_id is not null")
                .bind("tenant_id", tenantId)
                .bind("project_id", projectId)
                .fetch().rowsUpdated()
                .then(this.databaseClient.sql("delete from s_system.kerberos_identity where tenant_id = :tenant_id and project_id = :project_id")
                        .bind("tenant_id", tenantId)
                        .bind("project_id", projectId)
                        .fetch().rowsUpdated());
    }
}
