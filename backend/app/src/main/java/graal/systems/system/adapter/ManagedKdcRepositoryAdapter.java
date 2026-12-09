package graal.systems.system.adapter;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The rows of the managed KDCs (lot KG1): {@code s_system.kerberos_kdc} and {@code s_system.kerberos_principal}; and their
 * trusts (lot KG3, {@code s_system.kerberos_trust}). A KDC read here carries its ACTIVE trusts
 * ({@link ManagedKdc#getTrustEntries()}), so that every patch of its Deployment keeps them.
 */
public interface ManagedKdcRepositoryAdapter {

    Mono<ManagedKdc> findKdc(String tenantId);

    /** Fails with a unique violation if the tenant already has one. */
    Mono<ManagedKdc> createKdc(ManagedKdc kdc);

    /** Deletes the KDC and its principals. */
    Mono<Void> deleteKdc(String tenantId, String kdcId);

    Mono<Void> touchKdc(String tenantId, String kdcId, java.time.Instant updated);

    /** The principals the KDC serves: retired user principals excluded. */
    Flux<ManagedKdcPrincipal> findPrincipals(String tenantId, String kdcId);

    /** Retired user principals excluded. */
    Mono<ManagedKdcPrincipal> findPrincipal(String tenantId, String kdcId, String principalId);

    Mono<ManagedKdcPrincipal> findPrincipalByName(String tenantId, String kdcId, String name);

    /** Inserts the principal; empty when a principal of that name (or, for a user, of that subject) already exists. */
    Mono<ManagedKdcPrincipal> createPrincipal(ManagedKdcPrincipal principal);

    /**
     * A user principal is REVOKED by the administrator ({@code retired}, reason {@code admin}: out of the KDC, never revived
     * by its user nor by the synchronisation of DK1) — ALREADY revoked by the directory too (revue de DK1, 2026-12-06), its
     * reason becoming {@code admin}; {@code deleted} stays. Its KKDCP routing key is renewed. Any other kind is deleted.
     */
    Mono<Void> deletePrincipal(String tenantId, String kdcId, String principalId);

    /** The user principal frozen to {@code subject}, retired or not (lot KG2b). */
    Mono<ManagedKdcPrincipal> findUserPrincipalBySubject(String tenantId, String kdcId, String subject);

    /** The name frozen to {@code subject} in the TENANT (any KDC it ever had), or empty. */
    Mono<String> findUserNameBySubject(String tenantId, String subject);

    /**
     * Freezes {@code name} to {@code subject} in the tenant if neither is bound yet; returns the subject that holds the name
     * afterwards (the caller's, or another one), empty if the name is free but the subject holds another name.
     */
    Mono<String> bindUserName(String tenantId, String name, String subject, java.time.Instant created);

    /** The user principals the KDC serves (retired ones excluded): the cap of 500. */
    Mono<Long> countActiveUserPrincipals(String tenantId, String kdcId);

    /** The {@code sso_users} switch of the KDC (lot KG2b). */
    Mono<Void> setSsoUsers(String tenantId, String kdcId, boolean ssoUsers, java.time.Instant updated);

    /** kvno + 1, the new principal. */
    Mono<ManagedKdcPrincipal> rotatePrincipal(String tenantId, String kdcId, String principalId);

    // --- lot KG2c ------------------------------------------------------------------------------------------------------

    /**
     * The KDC whose FORMER KKDCP routing key is {@code proxyId} (any tenant: the key IS the lookup) and whose deadline
     * ({@code proxy_id_until}) is still ahead by the clock of PostgreSQL, or empty (second review of DK1, 2026-12-07).
     */
    Mono<ManagedKdc> findKdcByProxyId(String proxyId);

    /** The KDC whose former KKDCP routing key is {@code proxyId}, its deadline ignored ({@code former-kdc-key: keep}). */
    Mono<ManagedKdc> findKdcByProxyIdIgnoringDeadline(String proxyId);

    /**
     * The former KKDCP routing key of every KDC past its deadline set to NULL, by the clock of PostgreSQL (second review of
     * DK1, 2026-12-07); the number of KDCs changed.
     */
    Mono<Long> retireFormerKdcProxyIds();

    /** Every managed KDC (the daily reconciliation of the users, on the leader). */
    Flux<ManagedKdc> findAllKdcs();

    /** The principals of the KDC, retired user principals INCLUDED (the administrator's list with {@code include_retired}). */
    Flux<ManagedKdcPrincipal> findPrincipalsIncludingRetired(String tenantId, String kdcId);

    /** The cap of user principals is reached: nothing was written. */
    final class UserLimitReached extends RuntimeException {
        public UserLimitReached() {
            super("user limit reached", null, false, false);
        }
    }

    /**
     * Inserts a USER principal if the KDC serves fewer than {@code max} users, COUNTED UNDER A LOCK of the KDC (advisory,
     * transaction-scoped): N concurrent creations never exceed the cap. Empty when a principal of that name or subject
     * exists; {@link UserLimitReached} at the cap.
     */
    Mono<ManagedKdcPrincipal> createUserPrincipal(ManagedKdcPrincipal principal, int max);

    /**
     * A REVOKED user principal back in the KDC ({@code retired} false, its reason cleared, a NEW KKDCP routing key), under the same lock and cap; empty when no retired
     * user principal has this id; {@link UserLimitReached} at the cap.
     */
    Mono<ManagedKdcPrincipal> restoreUserPrincipal(String tenantId, String kdcId, String principalId, int max);

    // --- lot DK1 (ADR 0125) : les principaux d'utilisateur créés d'avance -----------------------------------------------

    /**
     * REVOKES an ACTIVE user principal with {@code reason} ({@code ManagedKdcPrincipal.REVOKED_*}) and renews its KKDCP
     * routing key; false when there is no active user principal of that id (already revoked: its reason is kept — except
     * {@code deleted}, which replaces {@code directory}).
     */
    Mono<Boolean> revokeUserPrincipal(String tenantId, String kdcId, String principalId, String reason);

    /** The persons the KDC does not publish (lot DK1), by {@code sub}. */
    Flux<graal.systems.system.ManagedKdcUserIssue> findUserIssues(String tenantId, String kdcId);

    /**
     * Replaces the persons the KDC does not publish by {@code issues} and notes the end of the round ({@code users_synced_at}),
     * in one transaction.
     */
    Mono<Void> replaceUserIssues(String tenantId, String kdcId, java.util.List<graal.systems.system.ManagedKdcUserIssue> issues,
                                 java.time.Instant syncedAt);

    // --- revue de DK1 (2026-12-06) ------------------------------------------------------------------------------------

    /** The principal of that id, retired user principals INCLUDED (the administrator's DELETE of a revoked one). */
    Mono<ManagedKdcPrincipal> findPrincipalIncludingRetired(String tenantId, String kdcId, String principalId);

    /** The ACTIVE user principal whose KKDCP routing key is {@code proxyId} (any tenant: the key IS the lookup), or empty. */
    Mono<ManagedKdcPrincipal> findActiveUserPrincipalByProxyId(String proxyId);

    /**
     * True when a run or service principal of the KDC has {@code name} as its first component, case aside
     * ({@code hdfs/nn@REALM}, {@code run/<projet>@REALM}): the DEFAULT rule of {@code auth_to_local} maps both to the same
     * local user, so a person never gets that name.
     */
    Mono<Boolean> nameShadowsAServicePrincipal(String tenantId, String kdcId, String name);

    /**
     * The list of the rows may not have reached the Deployment (a refused patch, or a round whose rows changed, before its
     * patch): the mark becomes NOW by the clock of PostgreSQL (second review of DK1, 2026-12-07: never the clock of a
     * replica), the LATEST such instant (never moved back).
     */
    Mono<Void> markPrincipalsPending(String tenantId, String kdcId);

    /** Now, by the clock of PostgreSQL: the {@code upTo} of {@link #clearPrincipalsPending}, read before the patch reads the list. */
    Mono<java.time.Instant> databaseNow();

    /**
     * A patch that read the list after {@code upTo} (an instant of {@link #databaseNow}) succeeded: a mark set at or before
     * {@code upTo} is cleared; a later one (a change this patch may not carry) stays.
     */
    Mono<Void> clearPrincipalsPending(String tenantId, String kdcId, java.time.Instant upTo);

    // --- lot KG3 : les confiances inter-realms (s_system.kerberos_trust) -----------------------------------------------

    /** The cap of trusts is reached: nothing was written. */
    final class TrustLimitReached extends RuntimeException {
        public TrustLimitReached() {
            super("trust limit reached", null, false, false);
        }
    }

    /** The ACTIVE trusts of the KDC (retired ones excluded), by partner realm. */
    Flux<ManagedKdcTrust> findTrusts(String tenantId, String kdcId);

    /** An ACTIVE trust, or empty. */
    Mono<ManagedKdcTrust> findTrust(String tenantId, String kdcId, String trustId);

    /**
     * Inserts an active trust of {@code trust.partnerRealm} UNDER A LOCK of the KDC (advisory, transaction-scoped): its kvno
     * is the highest kvno this KDC EVER had for that partner, retired trusts included, plus one (a password once revoked
     * never comes back). Empty when an active trust of that partner exists; {@link TrustLimitReached} at {@code max}.
     */
    Mono<ManagedKdcTrust> createTrust(ManagedKdcTrust trust, int max);

    /** kvno + 1; {@code previous_kvno} = the former kvno when {@code keepPrevious}, otherwise none. Empty if not active. */
    Mono<ManagedKdcTrust> rotateTrust(String tenantId, String kdcId, String trustId, boolean keepPrevious, java.time.Instant updated);

    /** RETIRES an active trust (kept for its kvno); false when there is none of that id. */
    Mono<Boolean> retireTrust(String tenantId, String kdcId, String trustId, java.time.Instant retired);

    /** Puts back a trust retired by a refused patch (revue KG3 n° 1: a revocation that failed must stay visible). */
    Mono<Void> unretireTrust(String tenantId, String kdcId, String trustId);

    /** Puts back the keys of a trust after a refused patch of its rotation (revue KG3 n° 6). */
    Mono<Void> setTrustKeys(String tenantId, String kdcId, String trustId, int kvno, Integer previousKvno);

    /**
     * Runs {@code work} — read the KDC and its lists, render, patch its Deployment — under a lock of THIS KDC held until it
     * ends (advisory, transaction-scoped, every replica): two patches never cross, so the last one always carries the last
     * committed state (revue KG3 n° 2 : a JSON merge patch is last-writer-wins; without it, a patch begun before the
     * retirement of a trust could put the trust back in the pod).
     */
    <T> Mono<T> underKdcLock(String kdcId, Mono<T> work);
}
