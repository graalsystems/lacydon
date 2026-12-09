package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.time.Instant;

/**
 * The MANAGED Kerberos KDC of a tenant (lot KG1): one MIT KDC per tenant, isolated (process, database, key, realm,
 * network), deployed by graal-api in the namespace of a trusted infrastructure PRIVATE to the tenant, like a managed
 * warehouse (ADR 0100). Stateless: its database is derived from a ROOT key ({@link KdcKeys}) sealed in the tenant's vault
 * ({@code rootSecretId}, never returned) and from the list of its principals.
 */
@Data
public class ManagedKdc {

    public static final String STOPPED = "stopped";
    public static final String STARTING = "starting";
    public static final String RUNNING = "running";
    public static final String FAILED = "failed";
    public static final String UNKNOWN = "unknown";
    /** The port of the Service (the pod listens on 8888, unprivileged). */
    public static final int PORT = 88;

    private String id;
    private String tenantId;
    private String infrastructureId;
    private String realm;
    /** The sealed secret that carries the root key: never in a response. */
    private String rootSecretId;
    /**
     * The users of the tenant get a ticket of this KDC by their SSO (lot KG2, ADR 0114 addendum): PKINIT is on in the pod
     * ({@code GRAAL_KDC_PKINIT=1}, authority derived from the root key, {@link KdcPkinit}). False by default.
     */
    private boolean ssoUsers;
    /**
     * The routing key of the HTTPS KDC proxy of this KDC (lot KG2c, MS-KKDCP): 128 random bits in hex, set at the creation,
     * never chosen by a caller. {@code POST /kerberos/kdcproxy/<proxyId>} relays to THIS KDC only. Not a secret (it is in the
     * {@code krb5.conf} of every user), not guessable either. Since the review of DK1 (2026-12-06) each USER has its own
     * ({@link ManagedKdcPrincipal#getProxyId()}), the one {@code me/client-config} renders; this former key of the KDC still
     * relays TGS-REQ only (the tickets of a {@code krb5.conf} written before, until its next {@code graal kinit}), never an
     * AS-REQ. Second review of DK1 (2026-12-07): null for a KDC created since, and set to NULL past {@link #proxyIdUntil}.
     */
    private String proxyId;
    /**
     * The deadline of the former {@link #proxyId} (second review of DK1, 2026-12-07, column {@code proxy_id_until}): the
     * instant the changelog {@code job-updates-2026-12-07-kerberos-dk1-revue-2} ran (the deployment of this version, at or
     * after the one of the first review, which stopped every AS-REQ by that key) plus 12 h — a user TGT obtained by that
     * key before was valid 8 h at most and never renewable ({@code graal-kdc.sh} before the first review), plus the
     * rollout and the clocks. Compared with the clock of PostgreSQL; read for the tests and the logs only.
     */
    private Instant proxyIdUntil;
    /**
     * The ACTIVE cross-realm trusts (lot KG3) as the image reads them ({@code GRAAL_KDC_TRUSTS}: the entries of
     * {@link ManagedKdcTrust#entry()}, sorted, space-separated), read with the KDC (not a column of its row); empty: none.
     */
    private String trustEntries = "";
    private Instant created;
    private Instant updated;
    /**
     * The end of the last synchronisation of the users of the tenant with this KDC (lot DK1, ADR 0125: principals created in
     * advance, revoked at the deactivation); null before the first one.
     */
    private Instant usersSyncedAt;
    /**
     * Since when the list of the rows has not reached the Deployment (revue de DK1, 2026-12-06): set when a patch fails, or
     * by a round BEFORE its patch (its rows already changed), cleared by the next patch that succeeds, under the lock of
     * the KDC. Read by every round of the leader: a patch that failed is pushed again even after a change of leader.
     * Null: the KDC serves its rows.
     */
    private Instant principalsPendingSince;
    /** The persons this KDC does not publish (lot DK1), read for the administrator only; not a column of the row. */
    private java.util.List<ManagedKdcUserIssue> userIssues;

    /** Read from the cluster, not persisted. */
    private String state;
    /** {@code <name>.<namespace>.svc.cluster.local}, set by the scheduler, not persisted. */
    private String host;

    /** {@code host:88}, the KDC a {@code krb5.conf} names. */
    public String kdcAddress() {
        return this.host == null ? null : this.host + ":" + PORT;
    }
}
