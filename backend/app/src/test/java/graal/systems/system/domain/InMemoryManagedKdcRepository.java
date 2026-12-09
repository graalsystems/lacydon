package graal.systems.system.domain;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The rows of the managed KDCs in memory, with the semantics of {@code R2dbcManagedKdcRepositoryAdapterImpl} that the
 * synchronisation of DK1 relies on (revocation with a reason, restoration under the cap, frozen names, issues). Every read
 * returns COPIES, as rows read again from a database would be. No trusts (lot KG3): none in these tests.
 */
public class InMemoryManagedKdcRepository implements ManagedKdcRepositoryAdapter {

    final Map<String, ManagedKdc> kdcs = new ConcurrentHashMap<>();
    /** By principal id. */
    final Map<String, ManagedKdcPrincipal> principals = new LinkedHashMap<>();
    /** (tenant|name) → sub. */
    final Map<String, String> bindings = new LinkedHashMap<>();
    /** kdc → (sub → issue). */
    final Map<String, Map<String, ManagedKdcUserIssue>> issues = new ConcurrentHashMap<>();

    public synchronized void put(ManagedKdc kdc) {
        this.kdcs.put(kdc.getTenantId(), copy(kdc));
    }

    public synchronized void put(ManagedKdcPrincipal p) {
        this.principals.put(p.getId(), copy(p));
    }

    public synchronized void bind(String tenantId, String name, String subject) {
        this.bindings.put(tenantId + "|" + name, subject);
    }

    public synchronized List<ManagedKdcPrincipal> all() {
        return this.principals.values().stream().map(InMemoryManagedKdcRepository::copy).toList();
    }

    public synchronized ManagedKdcPrincipal bySubject(String subject) {
        return this.principals.values().stream().filter(p -> subject.equals(p.getUserSubject())).findFirst().map(InMemoryManagedKdcRepository::copy).orElse(null);
    }

    static ManagedKdc copy(ManagedKdc k) {
        ManagedKdc c = new ManagedKdc();
        c.setId(k.getId());
        c.setTenantId(k.getTenantId());
        c.setInfrastructureId(k.getInfrastructureId());
        c.setRealm(k.getRealm());
        c.setRootSecretId(k.getRootSecretId());
        c.setSsoUsers(k.isSsoUsers());
        c.setProxyId(k.getProxyId());
        c.setProxyIdUntil(k.getProxyIdUntil());
        c.setTrustEntries(k.getTrustEntries());
        c.setCreated(k.getCreated());
        c.setUpdated(k.getUpdated());
        c.setUsersSyncedAt(k.getUsersSyncedAt());
        c.setPrincipalsPendingSince(k.getPrincipalsPendingSince());
        c.setHost(k.getHost());
        return c;
    }

    static ManagedKdcPrincipal copy(ManagedKdcPrincipal p) {
        ManagedKdcPrincipal c = new ManagedKdcPrincipal();
        c.setId(p.getId());
        c.setKdcId(p.getKdcId());
        c.setTenantId(p.getTenantId());
        c.setName(p.getName());
        c.setKind(p.getKind());
        c.setProjectId(p.getProjectId());
        c.setUserSubject(p.getUserSubject());
        c.setRetired(p.isRetired());
        c.setRetiredReason(p.getRetiredReason());
        c.setProxyId(p.getProxyId());
        c.setKvno(p.getKvno());
        c.setCreated(p.getCreated());
        return c;
    }

    private synchronized List<ManagedKdcPrincipal> of(String tenantId, String kdcId, boolean retiredToo) {
        return this.principals.values().stream()
                .filter(p -> tenantId.equals(p.getTenantId()) && kdcId.equals(p.getKdcId()) && (retiredToo || !p.isRetired()))
                .sorted(Comparator.comparing(ManagedKdcPrincipal::getName))
                .map(InMemoryManagedKdcRepository::copy)
                .toList();
    }

    private synchronized long activeUsers(String tenantId, String kdcId) {
        return of(tenantId, kdcId, false).stream().filter(p -> ManagedKdcPrincipal.USER.equals(p.getKind())).count();
    }

    @Override
    public Mono<ManagedKdc> findKdc(String tenantId) {
        return Mono.fromSupplier(() -> {
            ManagedKdc k = this.kdcs.get(tenantId);
            return k == null ? null : copy(k);
        });
    }

    @Override
    public Mono<ManagedKdc> createKdc(ManagedKdc kdc) {
        put(kdc);
        return Mono.just(kdc);
    }

    @Override
    public synchronized Mono<Void> deleteKdc(String tenantId, String kdcId) {
        this.kdcs.remove(tenantId);
        this.principals.values().removeIf(p -> kdcId.equals(p.getKdcId()));
        this.issues.remove(kdcId);
        return Mono.empty();
    }

    @Override
    public Mono<Void> touchKdc(String tenantId, String kdcId, Instant updated) {
        return Mono.empty();
    }

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipals(String tenantId, String kdcId) {
        return Flux.defer(() -> Flux.fromIterable(of(tenantId, kdcId, false)));
    }

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipal(String tenantId, String kdcId, String principalId) {
        return findPrincipals(tenantId, kdcId).filter(p -> principalId.equals(p.getId())).next();
    }

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipalByName(String tenantId, String kdcId, String name) {
        return findPrincipalsIncludingRetired(tenantId, kdcId).filter(p -> name.equals(p.getName())).next();
    }

    @Override
    public synchronized Mono<ManagedKdcPrincipal> createPrincipal(ManagedKdcPrincipal principal) {
        boolean exists = this.principals.values().stream().anyMatch(p -> p.getKdcId().equals(principal.getKdcId())
                && (p.getName().equals(principal.getName())
                || (principal.getUserSubject() != null && principal.getUserSubject().equals(p.getUserSubject()))));
        if (exists) {
            return Mono.empty();
        }
        this.principals.put(principal.getId(), copy(principal));
        return Mono.just(copy(principal));
    }

    @Override
    public synchronized Mono<Void> deletePrincipal(String tenantId, String kdcId, String principalId) {
        ManagedKdcPrincipal p = this.principals.get(principalId);
        if (p != null && tenantId.equals(p.getTenantId()) && kdcId.equals(p.getKdcId())) {
            if (ManagedKdcPrincipal.USER.equals(p.getKind())) {
                // Revue de DK1 : already revoked by the directory, it becomes the administrator's; `deleted` stays.
                p.setRetiredReason(ManagedKdcPrincipal.REVOKED_DELETED.equals(p.getRetiredReason()) ? ManagedKdcPrincipal.REVOKED_DELETED
                        : ManagedKdcPrincipal.REVOKED_BY_ADMIN);
                p.setRetired(true);
                p.setProxyId(ManagedKdcManager.generateProxyId());
            } else {
                this.principals.remove(principalId);
            }
        }
        return Mono.empty();
    }

    @Override
    public Mono<ManagedKdcPrincipal> findUserPrincipalBySubject(String tenantId, String kdcId, String subject) {
        return findPrincipalsIncludingRetired(tenantId, kdcId).filter(p -> subject.equals(p.getUserSubject())).next();
    }

    @Override
    public synchronized Mono<String> findUserNameBySubject(String tenantId, String subject) {
        return Mono.justOrEmpty(this.bindings.entrySet().stream()
                .filter(e -> e.getKey().startsWith(tenantId + "|") && subject.equals(e.getValue()))
                .map(e -> e.getKey().substring(tenantId.length() + 1))
                .findFirst());
    }

    @Override
    public synchronized Mono<String> bindUserName(String tenantId, String name, String subject, Instant created) {
        boolean subjectBound = this.bindings.entrySet().stream().anyMatch(e -> e.getKey().startsWith(tenantId + "|") && subject.equals(e.getValue()));
        if (!this.bindings.containsKey(tenantId + "|" + name) && !subjectBound) {
            this.bindings.put(tenantId + "|" + name, subject);
        }
        return Mono.justOrEmpty(this.bindings.get(tenantId + "|" + name));
    }

    @Override
    public synchronized Mono<Long> countActiveUserPrincipals(String tenantId, String kdcId) {
        return Mono.just(activeUsers(tenantId, kdcId));
    }

    @Override
    public synchronized Mono<Void> setSsoUsers(String tenantId, String kdcId, boolean ssoUsers, Instant updated) {
        ManagedKdc k = this.kdcs.get(tenantId);
        if (k != null && kdcId.equals(k.getId())) {
            k.setSsoUsers(ssoUsers);
        }
        return Mono.empty();
    }

    @Override
    public synchronized Mono<ManagedKdcPrincipal> rotatePrincipal(String tenantId, String kdcId, String principalId) {
        ManagedKdcPrincipal p = this.principals.get(principalId);
        if (p == null || p.isRetired()) {
            return Mono.empty();
        }
        p.setKvno(p.getKvno() + 1);
        return Mono.just(copy(p));
    }

    @Override
    public Mono<ManagedKdc> findKdcByProxyId(String proxyId) {
        Instant now = databaseClock();
        return Flux.fromIterable(this.kdcs.values()).filter(k -> Objects.equals(proxyId, k.getProxyId())
                && k.getProxyIdUntil() != null && k.getProxyIdUntil().isAfter(now)).map(InMemoryManagedKdcRepository::copy).next();
    }

    @Override
    public Mono<ManagedKdc> findKdcByProxyIdIgnoringDeadline(String proxyId) {
        return Flux.fromIterable(this.kdcs.values()).filter(k -> Objects.equals(proxyId, k.getProxyId()))
                .map(InMemoryManagedKdcRepository::copy).next();
    }

    @Override
    public synchronized Mono<Long> retireFormerKdcProxyIds() {
        Instant now = databaseClock();
        long count = 0;
        for (ManagedKdc k : this.kdcs.values()) {
            if (k.getProxyId() != null && k.getProxyIdUntil() != null && !k.getProxyIdUntil().isAfter(now)) {
                k.setProxyId(null);
                k.setProxyIdUntil(null);
                count++;
            }
        }
        return Mono.just(count);
    }

    /**
     * The clock of « PostgreSQL »: ONE clock for every replica, strictly increasing ({@code clock_timestamp()}), shifted by
     * {@link #databaseOffset} for the tests of the deadline.
     */
    private final java.util.concurrent.atomic.AtomicLong lastDatabaseNanos = new java.util.concurrent.atomic.AtomicLong();
    volatile java.time.Duration databaseOffset = java.time.Duration.ZERO;

    Instant databaseClock() {
        Instant wall = Instant.now().plus(this.databaseOffset);
        long nanos = wall.getEpochSecond() * 1_000_000_000L + wall.getNano();
        long next = this.lastDatabaseNanos.updateAndGet(last -> Math.max(last + 1_000, nanos));
        return Instant.ofEpochSecond(0, next);
    }

    @Override
    public Mono<Instant> databaseNow() {
        return Mono.fromSupplier(this::databaseClock);
    }

    @Override
    public Flux<ManagedKdc> findAllKdcs() {
        return Flux.defer(() -> Flux.fromIterable(new ArrayList<>(this.kdcs.values())).map(InMemoryManagedKdcRepository::copy));
    }

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipalsIncludingRetired(String tenantId, String kdcId) {
        return Flux.defer(() -> Flux.fromIterable(of(tenantId, kdcId, true)));
    }

    @Override
    public synchronized Mono<ManagedKdcPrincipal> createUserPrincipal(ManagedKdcPrincipal principal, int max) {
        if (activeUsers(principal.getTenantId(), principal.getKdcId()) >= max) {
            return Mono.error(new UserLimitReached());
        }
        return createPrincipal(principal);
    }

    @Override
    public synchronized Mono<ManagedKdcPrincipal> restoreUserPrincipal(String tenantId, String kdcId, String principalId, int max) {
        ManagedKdcPrincipal p = this.principals.get(principalId);
        if (p == null || !p.isRetired() || !ManagedKdcPrincipal.USER.equals(p.getKind()) || !kdcId.equals(p.getKdcId())) {
            return Mono.empty();
        }
        if (activeUsers(tenantId, kdcId) >= max) {
            return Mono.error(new UserLimitReached());
        }
        p.setRetired(false);
        p.setRetiredReason(null);
        p.setProxyId(ManagedKdcManager.generateProxyId());
        return Mono.just(copy(p));
    }

    @Override
    public synchronized Mono<Boolean> revokeUserPrincipal(String tenantId, String kdcId, String principalId, String reason) {
        ManagedKdcPrincipal p = this.principals.get(principalId);
        if (p == null || !ManagedKdcPrincipal.USER.equals(p.getKind()) || !kdcId.equals(p.getKdcId())) {
            return Mono.just(false);
        }
        boolean upgrade = p.isRetired() && ManagedKdcPrincipal.REVOKED_DELETED.equals(reason)
                && ManagedKdcPrincipal.REVOKED_BY_DIRECTORY.equals(p.getRetiredReason());
        if (p.isRetired() && !upgrade) {
            return Mono.just(false);
        }
        p.setRetired(true);
        p.setRetiredReason(reason);
        p.setProxyId(ManagedKdcManager.generateProxyId());
        return Mono.just(true);
    }

    @Override
    public Flux<ManagedKdcUserIssue> findUserIssues(String tenantId, String kdcId) {
        return Flux.defer(() -> Flux.fromIterable(new ArrayList<>(this.issues.getOrDefault(kdcId, Map.of()).values()))
                .map(i -> new ManagedKdcUserIssue(i.getUserId(), i.getUserSubject(), i.getName(), i.getReason(), i.getSince())));
    }

    @Override
    public synchronized Mono<Void> replaceUserIssues(String tenantId, String kdcId, List<ManagedKdcUserIssue> list, Instant syncedAt) {
        this.issueWrites++;
        if (this.kdcs.values().stream().noneMatch(k -> kdcId.equals(k.getId()))) {
            // A KDC deleted during the round: nothing left behind it (as the SQL's `where exists`).
            return Mono.empty();
        }
        Map<String, ManagedKdcUserIssue> replaced = new LinkedHashMap<>();
        list.forEach(i -> replaced.putIfAbsent(i.getUserSubject(), new ManagedKdcUserIssue(i.getUserId(), i.getUserSubject(), i.getName(),
                i.getReason(), i.getSince())));
        this.issues.put(kdcId, replaced);
        ManagedKdc k = this.kdcs.get(tenantId);
        if (k != null && kdcId.equals(k.getId())) {
            k.setUsersSyncedAt(syncedAt);
        }
        return Mono.empty();
    }

    /** How many times the issues were replaced (one per round that reached its end). */
    public volatile int issueWrites;

    @Override
    public Mono<ManagedKdcPrincipal> findPrincipalIncludingRetired(String tenantId, String kdcId, String principalId) {
        return findPrincipalsIncludingRetired(tenantId, kdcId).filter(p -> principalId.equals(p.getId())).next();
    }

    @Override
    public synchronized Mono<ManagedKdcPrincipal> findActiveUserPrincipalByProxyId(String proxyId) {
        return Mono.justOrEmpty(this.principals.values().stream()
                .filter(p -> proxyId.equals(p.getProxyId()) && ManagedKdcPrincipal.USER.equals(p.getKind()) && !p.isRetired())
                .findFirst().map(InMemoryManagedKdcRepository::copy));
    }

    @Override
    public synchronized Mono<Boolean> nameShadowsAServicePrincipal(String tenantId, String kdcId, String name) {
        return Mono.just(this.principals.values().stream().anyMatch(p -> tenantId.equals(p.getTenantId()) && kdcId.equals(p.getKdcId())
                && !ManagedKdcPrincipal.USER.equals(p.getKind()) && p.getName().split("/", 2)[0].equalsIgnoreCase(name)));
    }

    @Override
    public synchronized Mono<Void> markPrincipalsPending(String tenantId, String kdcId) {
        Instant at = databaseClock();
        ManagedKdc k = this.kdcs.get(tenantId);
        if (k != null && kdcId.equals(k.getId())) {
            k.setPrincipalsPendingSince(k.getPrincipalsPendingSince() == null || k.getPrincipalsPendingSince().isBefore(at) ? at : k.getPrincipalsPendingSince());
        }
        return Mono.empty();
    }

    @Override
    public synchronized Mono<Void> clearPrincipalsPending(String tenantId, String kdcId, Instant upTo) {
        ManagedKdc k = this.kdcs.get(tenantId);
        if (k != null && kdcId.equals(k.getId()) && k.getPrincipalsPendingSince() != null && !k.getPrincipalsPendingSince().isAfter(upTo)) {
            k.setPrincipalsPendingSince(null);
        }
        return Mono.empty();
    }

    /** The KDC as its row is now (the « list to push » mark of the leader). */
    public synchronized ManagedKdc kdc(String tenantId) {
        ManagedKdc k = this.kdcs.get(tenantId);
        return k == null ? null : copy(k);
    }

    // --- no trusts in these tests ---------------------------------------------------------------------------------------

    @Override
    public Flux<ManagedKdcTrust> findTrusts(String tenantId, String kdcId) {
        return Flux.empty();
    }

    @Override
    public Mono<ManagedKdcTrust> findTrust(String tenantId, String kdcId, String trustId) {
        return Mono.empty();
    }

    @Override
    public Mono<ManagedKdcTrust> createTrust(ManagedKdcTrust trust, int max) {
        return Mono.error(new UnsupportedOperationException("no trusts here"));
    }

    @Override
    public Mono<ManagedKdcTrust> rotateTrust(String tenantId, String kdcId, String trustId, boolean keepPrevious, Instant updated) {
        return Mono.empty();
    }

    @Override
    public Mono<Boolean> retireTrust(String tenantId, String kdcId, String trustId, Instant retired) {
        return Mono.just(false);
    }

    @Override
    public Mono<Void> unretireTrust(String tenantId, String kdcId, String trustId) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> setTrustKeys(String tenantId, String kdcId, String trustId, int kvno, Integer previousKvno) {
        return Mono.empty();
    }

    @Override
    public <T> Mono<T> underKdcLock(String kdcId, Mono<T> work) {
        return work;
    }
}
