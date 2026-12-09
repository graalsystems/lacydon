package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.ManagedKdcTrust;
import graal.systems.system.ManagedKdcUserIssue;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** Voir {@link ManagedKdcRepositoryAdapter} ; tables du changelog {@code job-updates-2026-11-08-kerberos-kdc}. */
@Service
public class R2dbcManagedKdcRepositoryAdapterImpl implements ManagedKdcRepositoryAdapter {

    private static final String PRINCIPAL_COLUMNS = "id, kdc_id, tenant_id, name, kind, project_id, user_subject, retired, retired_reason, proxy_id, kvno, created";
    /**
     * A new KKDCP routing key of a user principal (revue de DK1, 2026-12-06), computed by PostgreSQL in the statement that
     * revokes or restores it: two UUID v4 ({@code gen_random_uuid()}, from {@code pg_strong_random}) through SHA-256, 128 bits
     * kept — the expression of the changelog {@code job-updates-2026-11-09-kerberos-kdcproxy}.
     */
    static final String NEW_PROXY_ID = "substr(encode(sha256(convert_to(gen_random_uuid()::text || gen_random_uuid()::text, 'UTF8')), 'hex'), 1, 32)";
    private static final String KDC_COLUMNS = "id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated";
    /**
     * A KDC as it is read: its row and its ACTIVE trusts (lot KG3) as the image reads them, {@code PARTNER:in:kvno[:previous]}
     * sorted by partner — every patch of the Deployment rendered from a KDC read here keeps them.
     */
    private static final String KDC_SELECT = "select k.id, k.tenant_id, k.infrastructure_id, k.realm, k.root_secret_id, k.sso_users, k.proxy_id,"
            + " k.created, k.updated, k.users_synced_at, k.principals_pending_since, k.proxy_id_until, (select coalesce(string_agg(t.partner_realm || ':in:' || t.kvno || coalesce(':' || t.previous_kvno, ''), ' '"
            + " order by t.partner_realm), '') from s_system.kerberos_trust t where t.kdc_id = k.id and t.retired is null) as trust_entries"
            + " from s_system.kerberos_kdc k";
    private static final String TRUST_COLUMNS = "id, kdc_id, tenant_id, partner_realm, direction, kvno, previous_kvno, created, updated, retired";

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcManagedKdcRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static ManagedKdc kdc(Row row) {
        ManagedKdc k = new ManagedKdc();
        k.setId(row.get("id", String.class));
        k.setTenantId(row.get("tenant_id", String.class));
        k.setInfrastructureId(row.get("infrastructure_id", String.class));
        k.setRealm(row.get("realm", String.class));
        k.setRootSecretId(row.get("root_secret_id", String.class));
        k.setSsoUsers(Boolean.TRUE.equals(row.get("sso_users", Boolean.class)));
        k.setProxyId(row.get("proxy_id", String.class));
        k.setCreated(instant(row, "created"));
        k.setUpdated(instant(row, "updated"));
        k.setUsersSyncedAt(instant(row, "users_synced_at"));
        k.setPrincipalsPendingSince(instant(row, "principals_pending_since"));
        k.setProxyIdUntil(instant(row, "proxy_id_until"));
        String trusts = row.get("trust_entries", String.class);
        k.setTrustEntries(trusts == null ? "" : trusts);
        return k;
    }

    static ManagedKdcTrust trust(Row row) {
        ManagedKdcTrust t = new ManagedKdcTrust();
        t.setId(row.get("id", String.class));
        t.setKdcId(row.get("kdc_id", String.class));
        t.setTenantId(row.get("tenant_id", String.class));
        t.setPartnerRealm(row.get("partner_realm", String.class));
        t.setDirection(row.get("direction", String.class));
        Integer kvno = row.get("kvno", Integer.class);
        t.setKvno(kvno == null ? 1 : kvno);
        t.setPreviousKvno(row.get("previous_kvno", Integer.class));
        t.setCreated(instant(row, "created"));
        t.setUpdated(instant(row, "updated"));
        t.setRetired(instant(row, "retired"));
        return t;
    }

    static ManagedKdcPrincipal principal(Row row) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(row.get("id", String.class));
        p.setKdcId(row.get("kdc_id", String.class));
        p.setTenantId(row.get("tenant_id", String.class));
        p.setName(row.get("name", String.class));
        p.setKind(row.get("kind", String.class));
        p.setProjectId(row.get("project_id", String.class));
        p.setUserSubject(row.get("user_subject", String.class));
        p.setRetired(Boolean.TRUE.equals(row.get("retired", Boolean.class)));
        p.setRetiredReason(row.get("retired_reason", String.class));
        p.setProxyId(row.get("proxy_id", String.class));
        Integer kvno = row.get("kvno", Integer.class);
        p.setKvno(kvno == null ? 1 : kvno);
        p.setCreated(instant(row, "created"));
        return p;
    }

    @Override
    public Mono<ManagedKdc> findKdc(String tenantId) {
        return this.databaseClient.sql(KDC_SELECT + " where k.tenant_id = :tenant_id")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> kdc(row))
                .one();
    }

    @Override
    @Transactional
    public Mono<ManagedKdc> createKdc(ManagedKdc kdc) {
        // ADR 0114, K2 (revue de #941, écart n° 1) : l'unicité CROISÉE avec les realms déclarés, sous le verrou des noms de
        // realm du locataire (le même que createRealm), relâché au COMMIT.
        return R2dbcKerberosIdentityRepositoryAdapterImpl.lockRealmNames(this.databaseClient, kdc.getTenantId())
                .then(Mono.defer(() -> insertKdc(kdc)));
    }

    private Mono<ManagedKdc> insertKdc(ManagedKdc kdc) {
        return this.databaseClient.sql("insert into s_system.kerberos_kdc (" + KDC_COLUMNS + ")"
                        + " select :id, :tenant_id, :infrastructure_id, :realm, :root_secret_id, :sso_users, :proxy_id, :created, :updated"
                        + " where not exists (select 1 from s_system.kerberos_realm where tenant_id = :tenant_id and name = :realm)")
                .bind("id", kdc.getId())
                .bind("tenant_id", kdc.getTenantId())
                .bind("infrastructure_id", kdc.getInfrastructureId())
                .bind("realm", kdc.getRealm())
                .bind("root_secret_id", kdc.getRootSecretId())
                .bind("sso_users", kdc.isSsoUsers())
                .bind("proxy_id", fromOrEmpty(kdc.getProxyId(), String.class))
                .bind("created", utc(kdc.getCreated()))
                .bind("updated", utc(kdc.getUpdated()))
                .fetch().rowsUpdated()
                .flatMap(rows -> rows != null && rows > 0 ? Mono.just(kdc)
                        : Mono.error(new graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.RealmNameTaken(kdc.getRealm())));
    }

    @Override
    public Mono<Void> deleteKdc(String tenantId, String kdcId) {
        return this.databaseClient.sql("delete from s_system.kerberos_principal where tenant_id = :tenant_id and kdc_id = :kdc_id")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then()
                // Lot KG3 : ses confiances aussi (un KDC recréé a une autre clé racine, donc d'autres mots de passe).
                .then(this.databaseClient.sql("delete from s_system.kerberos_trust where tenant_id = :tenant_id and kdc_id = :kdc_id")
                        .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then())
                // Lot DK1 : les personnes qu'il ne publiait pas.
                .then(this.databaseClient.sql("delete from s_system.kerberos_user_issue where tenant_id = :tenant_id and kdc_id = :kdc_id")
                        .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then())
                .then(this.databaseClient.sql("delete from s_system.kerberos_kdc where tenant_id = :tenant_id and id = :kdc_id")
                        .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then());
    }

    @Override
    public Mono<Void> touchKdc(String tenantId, String kdcId, Instant updated) {
        return this.databaseClient.sql("update s_system.kerberos_kdc set updated = :updated where tenant_id = :tenant_id and id = :kdc_id")
                .bind("updated", utc(updated)).bind("tenant_id", tenantId).bind("kdc_id", kdcId).then();
    }

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipals(String tenantId, String kdcId) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and not retired order by name")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                .map((row, meta) -> principal(row))
                .all();
    }

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipal(String tenantId, String kdcId, String principalId) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and not retired")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                .map((row, meta) -> principal(row))
                .one();
    }

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipalByName(String tenantId, String kdcId, String name) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and name = :name")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("name", name)
                .map((row, meta) -> principal(row))
                .one();
    }

    @Override
    public Mono<ManagedKdcPrincipal> createPrincipal(ManagedKdcPrincipal p) {
        return this.databaseClient.sql("insert into s_system.kerberos_principal (" + PRINCIPAL_COLUMNS + ")"
                        + " values (:id, :kdc_id, :tenant_id, :name, :kind, :project_id, :user_subject, false, null, :proxy_id, :kvno, :created)"
                        + " on conflict do nothing")
                .bind("id", p.getId())
                .bind("kdc_id", p.getKdcId())
                .bind("tenant_id", p.getTenantId())
                .bind("name", p.getName())
                .bind("kind", p.getKind())
                .bind("project_id", fromOrEmpty(p.getProjectId(), String.class))
                .bind("user_subject", fromOrEmpty(p.getUserSubject(), String.class))
                .bind("proxy_id", fromOrEmpty(ManagedKdcPrincipal.USER.equals(p.getKind()) ? p.getProxyId() : null, String.class))
                .bind("kvno", p.getKvno())
                .bind("created", utc(p.getCreated()))
                .fetch().rowsUpdated()
                .flatMap(count -> count > 0 ? Mono.just(p) : Mono.empty());
    }

    @Override
    public Mono<Void> deletePrincipal(String tenantId, String kdcId, String principalId) {
        // A user principal stays as a tombstone (its name is never given to another sub); any other kind goes.
        // Lot DK1 : by the ADMINISTRATOR (reason admin) — the synchronisation never puts it back. Revue de DK1 (2026-12-06,
        // bloquant) : ALREADY revoked by the directory, it becomes the administrator's — before, `and not retired` kept
        // `directory` and the next round put it back at the person's reactivation, against the contract (« only POST
        // …/restore puts it back »). `deleted` (the account is gone from Keycloak) stays `deleted`. Its KKDCP routing key is
        // renewed.
        return this.databaseClient.sql("update s_system.kerberos_principal set retired = true,"
                        + " retired_reason = case when retired_reason = 'deleted' then 'deleted' else 'admin' end,"
                        + " proxy_id = " + NEW_PROXY_ID
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and kind = 'user'")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId).then()
                .then(this.databaseClient.sql("delete from s_system.kerberos_principal"
                                + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and kind <> 'user'")
                        .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId).then());
    }

    @Override
    public Mono<ManagedKdcPrincipal> findUserPrincipalBySubject(String tenantId, String kdcId, String subject) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and user_subject = :subject")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("subject", subject)
                .map((row, meta) -> principal(row))
                .one();
    }

    @Override
    public Mono<String> findUserNameBySubject(String tenantId, String subject) {
        return this.databaseClient.sql("select name from s_system.kerberos_user_binding where tenant_id = :tenant_id and user_subject = :subject")
                .bind("tenant_id", tenantId).bind("subject", subject)
                .map((row, meta) -> row.get("name", String.class))
                .one();
    }

    @Override
    public Mono<String> bindUserName(String tenantId, String name, String subject, Instant created) {
        return this.databaseClient.sql("insert into s_system.kerberos_user_binding (tenant_id, name, user_subject, created)"
                        + " values (:tenant_id, :name, :subject, :created) on conflict do nothing")
                .bind("tenant_id", tenantId).bind("name", name).bind("subject", subject).bind("created", utc(created))
                .then()
                .then(this.databaseClient.sql("select user_subject from s_system.kerberos_user_binding where tenant_id = :tenant_id and name = :name")
                        .bind("tenant_id", tenantId).bind("name", name)
                        .map((row, meta) -> row.get("user_subject", String.class))
                        .one());
    }

    @Override
    public Mono<Long> countActiveUserPrincipals(String tenantId, String kdcId) {
        return this.databaseClient.sql("select count(*) as n from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and kind = 'user' and not retired")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .defaultIfEmpty(0L);
    }

    @Override
    public Mono<Void> setSsoUsers(String tenantId, String kdcId, boolean ssoUsers, Instant updated) {
        return this.databaseClient.sql("update s_system.kerberos_kdc set sso_users = :sso_users, updated = :updated"
                        + " where tenant_id = :tenant_id and id = :kdc_id")
                .bind("sso_users", ssoUsers).bind("updated", utc(updated))
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then();
    }

    @Override
    public Mono<ManagedKdcPrincipal> rotatePrincipal(String tenantId, String kdcId, String principalId) {
        return this.databaseClient.sql("update s_system.kerberos_principal set kvno = kvno + 1"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and not retired returning " + PRINCIPAL_COLUMNS)
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                .map((row, meta) -> principal(row))
                .one();
    }

    // --- lot KG2c ------------------------------------------------------------------------------------------------------

    @Override
    public Mono<ManagedKdc> findKdcByProxyId(String proxyId) {
        return this.databaseClient.sql(KDC_SELECT + " where k.proxy_id = :proxy_id and k.proxy_id_until > now()")
                .bind("proxy_id", proxyId)
                .map((row, meta) -> kdc(row))
                .one();
    }

    @Override
    public Mono<ManagedKdc> findKdcByProxyIdIgnoringDeadline(String proxyId) {
        return this.databaseClient.sql(KDC_SELECT + " where k.proxy_id = :proxy_id")
                .bind("proxy_id", proxyId)
                .map((row, meta) -> kdc(row))
                .one();
    }

    @Override
    public Flux<ManagedKdc> findAllKdcs() {
        return this.databaseClient.sql(KDC_SELECT + " order by k.tenant_id")
                .map((row, meta) -> kdc(row))
                .all();
    }

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipalsIncludingRetired(String tenantId, String kdcId) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id order by name")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                .map((row, meta) -> principal(row))
                .all();
    }

    /**
     * The lock of the users of ONE KDC (revue KG2b : « compté sans verrou ») — transaction-scoped, released at the COMMIT,
     * after the insert: the next creation counts it (READ COMMITTED, a snapshot per statement).
     */
    private Mono<Void> lockUsers(String kdcId) {
        return this.databaseClient.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "kerberos-kdc-users/" + kdcId)
                .map((row, meta) -> 1)
                .one()
                .then();
    }

    private Mono<Void> underCap(String tenantId, String kdcId, int max) {
        return countActiveUserPrincipals(tenantId, kdcId)
                .flatMap(count -> count >= max ? Mono.<Void>error(new UserLimitReached()) : Mono.<Void>empty());
    }

    @Transactional
    @Override
    public Mono<ManagedKdcPrincipal> createUserPrincipal(ManagedKdcPrincipal principal, int max) {
        if (!ManagedKdcPrincipal.USER.equals(principal.getKind())) {
            return Mono.error(new IllegalArgumentException("createUserPrincipal: kind " + principal.getKind()));
        }
        return lockUsers(principal.getKdcId())
                .then(Mono.defer(() -> underCap(principal.getTenantId(), principal.getKdcId(), max)))
                .then(Mono.defer(() -> createPrincipal(principal)));
    }

    @Transactional
    @Override
    public Mono<ManagedKdcPrincipal> restoreUserPrincipal(String tenantId, String kdcId, String principalId, int max) {
        return lockUsers(kdcId)
                .then(Mono.defer(() -> this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                                + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and kind = 'user' and retired")
                        .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                        .map((row, meta) -> principal(row))
                        .one()))
                .flatMap(retired -> underCap(tenantId, kdcId, max)
                        .then(Mono.defer(() -> this.databaseClient.sql("update s_system.kerberos_principal set retired = false, retired_reason = null,"
                                        + " proxy_id = " + NEW_PROXY_ID
                                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and kind = 'user' and retired"
                                        + " returning " + PRINCIPAL_COLUMNS)
                                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                                .map((row, meta) -> principal(row))
                                .one())));
    }

    // --- lot DK1 (ADR 0125) ----------------------------------------------------------------------------------------------

    @Override
    public Mono<Boolean> revokeUserPrincipal(String tenantId, String kdcId, String principalId, String reason) {
        // Revue de DK1 (2026-12-06) : `deleted` (the account is gone from Keycloak) wins over `directory` — a person
        // deactivated in graal, then deleted from Keycloak, is never put back by a reactivation. Any other revoked principal
        // keeps its reason. The KKDCP routing key is renewed.
        return this.databaseClient.sql("update s_system.kerberos_principal set retired = true, retired_reason = :reason,"
                        + " proxy_id = " + NEW_PROXY_ID
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and kind = 'user'"
                        + " and (not retired or (:reason = 'deleted' and retired_reason = 'directory'))")
                .bind("reason", reason).bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                .fetch().rowsUpdated()
                .map(count -> count > 0);
    }

    private static final String ISSUE_COLUMNS = "kdc_id, tenant_id, user_subject, user_id, name, reason, since";

    @Override
    public Flux<ManagedKdcUserIssue> findUserIssues(String tenantId, String kdcId) {
        return this.databaseClient.sql("select " + ISSUE_COLUMNS + " from s_system.kerberos_user_issue"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id order by since, user_id")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                .map((row, meta) -> new ManagedKdcUserIssue(row.get("user_id", String.class), row.get("user_subject", String.class),
                        row.get("name", String.class), row.get("reason", String.class), instant(row, "since")))
                .all();
    }

    /**
     * Revue de DK1 (2026-12-06) : a DIFF, no longer « delete all, insert all » — a round where nothing changed writes
     * nothing but {@code users_synced_at}; a person whose issue changed (user id, name, reason, since) is deleted then
     * inserted, one that is gone is deleted.
     */
    @Transactional
    @Override
    public Mono<Void> replaceUserIssues(String tenantId, String kdcId, List<ManagedKdcUserIssue> issues, Instant syncedAt) {
        java.util.Map<String, ManagedKdcUserIssue> wanted = new java.util.LinkedHashMap<>();
        issues.forEach(issue -> wanted.putIfAbsent(issue.getUserSubject(), issue));
        return findUserIssues(tenantId, kdcId).collectList().flatMap(previous -> {
            java.util.Map<String, ManagedKdcUserIssue> before = new java.util.HashMap<>();
            previous.forEach(issue -> before.put(issue.getUserSubject(), issue));
            List<String> deleted = new java.util.ArrayList<>();
            before.forEach((subject, issue) -> {
                if (!sameIssue(issue, wanted.get(subject))) {
                    deleted.add(subject);
                }
            });
            List<ManagedKdcUserIssue> inserted = wanted.values().stream()
                    .filter(issue -> !sameIssue(before.get(issue.getUserSubject()), issue))
                    .toList();
            return Flux.fromIterable(deleted)
                    .concatMap(subject -> this.databaseClient.sql("delete from s_system.kerberos_user_issue"
                                    + " where tenant_id = :tenant_id and kdc_id = :kdc_id and user_subject = :subject")
                            .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("subject", subject).then())
                    .thenMany(Flux.fromIterable(inserted)
                            .concatMap(issue -> this.databaseClient.sql("insert into s_system.kerberos_user_issue (" + ISSUE_COLUMNS + ")"
                                            // A KDC deleted during the round: nothing left behind it.
                                            + " select :kdc_id, :tenant_id, :subject, :user_id, :name, :reason, :since"
                                            + " where exists (select 1 from s_system.kerberos_kdc where tenant_id = :tenant_id and id = :kdc_id)"
                                            + " on conflict do nothing")
                                    .bind("kdc_id", kdcId).bind("tenant_id", tenantId).bind("subject", issue.getUserSubject())
                                    .bind("user_id", issue.getUserId()).bind("name", fromOrEmpty(issue.getName(), String.class))
                                    .bind("reason", issue.getReason()).bind("since", utc(issue.getSince()))
                                    .then()))
                    .then(this.databaseClient.sql("update s_system.kerberos_kdc set users_synced_at = :synced where tenant_id = :tenant_id and id = :kdc_id")
                            .bind("synced", utc(syncedAt)).bind("tenant_id", tenantId).bind("kdc_id", kdcId).then());
        });
    }

    /** The same row: user id, name, reason and since (to the microsecond, PostgreSQL's precision). */
    static boolean sameIssue(ManagedKdcUserIssue a, ManagedKdcUserIssue b) {
        if (a == null || b == null) {
            return a == b;
        }
        return java.util.Objects.equals(a.getUserId(), b.getUserId()) && java.util.Objects.equals(a.getName(), b.getName())
                && java.util.Objects.equals(a.getReason(), b.getReason())
                && java.util.Objects.equals(micros(a.getSince()), micros(b.getSince()));
    }

    private static Instant micros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    // --- revue de DK1 (2026-12-06) ---------------------------------------------------------------------------------------

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipalIncludingRetired(String tenantId, String kdcId, String principalId) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", principalId)
                .map((row, meta) -> principal(row))
                .one();
    }

    @Override
    public Mono<ManagedKdcPrincipal> findActiveUserPrincipalByProxyId(String proxyId) {
        return this.databaseClient.sql("select " + PRINCIPAL_COLUMNS + " from s_system.kerberos_principal"
                        + " where proxy_id = :proxy_id and kind = 'user' and not retired")
                .bind("proxy_id", proxyId)
                .map((row, meta) -> principal(row))
                .one();
    }

    @Override
    public Mono<Boolean> nameShadowsAServicePrincipal(String tenantId, String kdcId, String name) {
        return this.databaseClient.sql("select exists (select 1 from s_system.kerberos_principal"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and kind <> 'user'"
                        + " and lower(split_part(name, '/', 1)) = lower(:name)) as taken")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("name", name)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("taken", Boolean.class)))
                .one()
                .defaultIfEmpty(Boolean.FALSE);
    }

    @Override
    public Mono<Long> retireFormerKdcProxyIds() {
        return this.databaseClient.sql("update s_system.kerberos_kdc set proxy_id = null, proxy_id_until = null"
                        + " where proxy_id is not null and proxy_id_until <= now()")
                .fetch().rowsUpdated();
    }

    @Override
    public Mono<Void> markPrincipalsPending(String tenantId, String kdcId) {
        // Seconde revue de DK1 (2026-12-07) : l'horloge de PostgreSQL (clock_timestamp, pas now() : l'instant de
        // l'instruction, même dans une transaction longue), jamais celle de la réplique.
        return this.databaseClient.sql("update s_system.kerberos_kdc"
                        + " set principals_pending_since = greatest(coalesce(principals_pending_since, clock_timestamp()), clock_timestamp())"
                        + " where tenant_id = :tenant_id and id = :kdc_id")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).then();
    }

    @Override
    public Mono<Instant> databaseNow() {
        return this.databaseClient.sql("select clock_timestamp() as now")
                .map((row, meta) -> instant(row, "now"))
                .one();
    }

    @Override
    public Mono<Void> clearPrincipalsPending(String tenantId, String kdcId, Instant upTo) {
        return this.databaseClient.sql("update s_system.kerberos_kdc set principals_pending_since = null"
                        + " where tenant_id = :tenant_id and id = :kdc_id and principals_pending_since <= :up_to")
                .bind("up_to", utc(upTo)).bind("tenant_id", tenantId).bind("kdc_id", kdcId).then();
    }

    // --- lot KG3 : les confiances ----------------------------------------------------------------------------------------

    @Override
    public Flux<ManagedKdcTrust> findTrusts(String tenantId, String kdcId) {
        return this.databaseClient.sql("select " + TRUST_COLUMNS + " from s_system.kerberos_trust"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and retired is null order by partner_realm")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                .map((row, meta) -> trust(row))
                .all();
    }

    @Override
    public Mono<ManagedKdcTrust> findTrust(String tenantId, String kdcId, String trustId) {
        return this.databaseClient.sql("select " + TRUST_COLUMNS + " from s_system.kerberos_trust"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and retired is null")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", trustId)
                .map((row, meta) -> trust(row))
                .one();
    }

    /** The lock of the trusts of ONE KDC: the count, the « active of that partner » and the kvno are read under it. */
    private Mono<Void> lockTrusts(String kdcId) {
        return this.databaseClient.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "kerberos-kdc-trusts/" + kdcId)
                .map((row, meta) -> 1)
                .one()
                .then();
    }

    @Transactional
    @Override
    public Mono<ManagedKdcTrust> createTrust(ManagedKdcTrust trust, int max) {
        String tenantId = trust.getTenantId();
        String kdcId = trust.getKdcId();
        return lockTrusts(kdcId)
                .then(Mono.defer(() -> this.databaseClient.sql("select count(*) filter (where retired is null) as active,"
                                + " count(*) filter (where retired is null and partner_realm = :partner) as same,"
                                + " coalesce(max(kvno) filter (where partner_realm = :partner), 0) as last"
                                + " from s_system.kerberos_trust where tenant_id = :tenant_id and kdc_id = :kdc_id")
                        .bind("partner", trust.getPartnerRealm()).bind("tenant_id", tenantId).bind("kdc_id", kdcId)
                        .map((row, meta) -> new long[]{row.get("active", Long.class), row.get("same", Long.class), row.get("last", Integer.class)})
                        .one()))
                .flatMap(counts -> {
                    if (counts[1] > 0) {
                        return Mono.<ManagedKdcTrust>empty();
                    }
                    if (counts[0] >= max) {
                        return Mono.<ManagedKdcTrust>error(new TrustLimitReached());
                    }
                    trust.setKvno((int) counts[2] + 1);
                    trust.setPreviousKvno(null);
                    return this.databaseClient.sql("insert into s_system.kerberos_trust (" + TRUST_COLUMNS + ")"
                                    + " values (:id, :kdc_id, :tenant_id, :partner, :direction, :kvno, null, :created, :updated, null)")
                            .bind("id", trust.getId()).bind("kdc_id", kdcId).bind("tenant_id", tenantId)
                            .bind("partner", trust.getPartnerRealm()).bind("direction", trust.getDirection())
                            .bind("kvno", trust.getKvno()).bind("created", utc(trust.getCreated())).bind("updated", utc(trust.getUpdated()))
                            .then()
                            .thenReturn(trust);
                });
    }

    @Override
    public Mono<ManagedKdcTrust> rotateTrust(String tenantId, String kdcId, String trustId, boolean keepPrevious, Instant updated) {
        return this.databaseClient.sql("update s_system.kerberos_trust set previous_kvno = case when :keep then kvno else null end,"
                        + " kvno = kvno + 1, updated = :updated"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and retired is null returning " + TRUST_COLUMNS)
                .bind("keep", keepPrevious).bind("updated", utc(updated))
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", trustId)
                .map((row, meta) -> trust(row))
                .one();
    }

    @Override
    public Mono<Boolean> retireTrust(String tenantId, String kdcId, String trustId, Instant retired) {
        return this.databaseClient.sql("update s_system.kerberos_trust set retired = :retired, updated = :retired"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and retired is null")
                .bind("retired", utc(retired)).bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", trustId)
                .fetch().rowsUpdated()
                .map(count -> count > 0);
    }

    @Override
    public Mono<Void> unretireTrust(String tenantId, String kdcId, String trustId) {
        return this.databaseClient.sql("update s_system.kerberos_trust set retired = null"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id and retired is not null")
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", trustId).then();
    }

    @Override
    public Mono<Void> setTrustKeys(String tenantId, String kdcId, String trustId, int kvno, Integer previousKvno) {
        return this.databaseClient.sql("update s_system.kerberos_trust set kvno = :kvno, previous_kvno = :previous"
                        + " where tenant_id = :tenant_id and kdc_id = :kdc_id and id = :id")
                .bind("kvno", kvno).bind("previous", fromOrEmpty(previousKvno, Integer.class))
                .bind("tenant_id", tenantId).bind("kdc_id", kdcId).bind("id", trustId).then();
    }

    @Transactional
    @Override
    public <T> Mono<T> underKdcLock(String kdcId, Mono<T> work) {
        return this.databaseClient.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "kerberos-kdc-patch/" + kdcId)
                .map((row, meta) -> 1)
                .one()
                .then(work);
    }
}
