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
 * A principal of a managed KDC (lot KG1): {@code run/<projectId>} (kind {@value #RUN}, created by graal-api for the runs of
 * a project; its keytab never leaves graal-api except into the Secret of a run) or a SERVICE principal declared by an
 * administrator of the tenant (kind {@value #SERVICE}, keytab downloadable). Its name carries no realm.
 */
@Data
public class ManagedKdcPrincipal {

    public static final String RUN = "run";
    public static final String SERVICE = "service";
    /** A user of the tenant (lot KG2): no key, a ticket by PKINIT only ({@code name:kvno:sso} for the image). */
    public static final String USER = "user";
    /** Revoked by the administrator of the tenant (or before DK1): only the administrator puts it back. */
    public static final String REVOKED_BY_ADMIN = "admin";
    /** Revoked because the person was deactivated, locked or removed in graal (lot DK1): put back at the reactivation. */
    public static final String REVOKED_BY_DIRECTORY = "directory";
    /** Revoked because the account is gone from Keycloak (daily reconciliation, lot KG2c): never put back automatically. */
    public static final String REVOKED_DELETED = "deleted";

    private String id;
    private String kdcId;
    private String tenantId;
    private String name;
    private String kind;
    private String projectId;
    /** The {@code sub} of the user a {@value #USER} principal is FROZEN to (lot KG2b); null otherwise. */
    private String userSubject;
    /**
     * A {@value #USER} principal deleted by an administrator: kept as a tombstone, out of the KDC's list, so that its
     * name is never given to another {@code sub}; the same {@code sub} gets it back at its next certificate.
     */
    private boolean retired;
    /**
     * Why a retired {@value #USER} principal was revoked (lot DK1, ADR 0125): {@value #REVOKED_BY_ADMIN} (the administrator's
     * DELETE; also a row revoked before DK1, whose reason is null), {@value #REVOKED_BY_DIRECTORY} (the person was
     * deactivated, locked or removed in graal — SCIM {@code active: false}, a locked user, a deleted user: put back when
     * the person is active again) or {@value #REVOKED_DELETED} (the account is gone from Keycloak: never put back
     * automatically). Null while the principal is active.
     */
    private String retiredReason;
    /**
     * The KKDCP routing key of THIS user (revue de DK1, 2026-12-06): 128 random bits in hex, set at the creation of a
     * {@value #USER} principal and RENEWED at each revocation and restoration — a {@code proxyId} read in a former
     * {@code krb5.conf} never reaches the KDC again. Given to its user alone ({@code me/client-config}, {@code proxy_url});
     * never in a view of the administrator. Null for a run or service principal.
     */
    private String proxyId;
    private int kvno = 1;
    private Instant created;
    /** {@code name@REALM}, for a response; not persisted. */
    private String principal;

    /** Why this principal is revoked, or null when it is not ({@value #REVOKED_BY_ADMIN} for a reason unknown). */
    public String revokedBy() {
        if (!this.retired) {
            return null;
        }
        return this.retiredReason == null ? REVOKED_BY_ADMIN : this.retiredReason;
    }

    /** {@code name:kvno} ({@code name:kvno:sso} for a user), one entry of {@code GRAAL_KDC_PRINCIPALS}. */
    public String entry() {
        return this.name + ":" + this.kvno + (USER.equals(this.kind) ? ":sso" : "");
    }
}
