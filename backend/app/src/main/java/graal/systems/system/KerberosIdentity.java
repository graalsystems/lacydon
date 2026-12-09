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
import java.util.List;
import java.util.Set;

/**
 * A Kerberos identity of a project (ADR 0114, lots K2 and K3, {@code s_system.kerberos_identity}): a principal, its realm
 * and the SOURCE of its key. A data connection designates it ({@code kerberos_identity_id}); a run carries one identity
 * only. Never a secret value: {@code secretId} names a platform secret (keytab or password), {@code secretName} and
 * {@code secretKey} a Secret of the namespace of an infrastructure that graal never reads (lot K3).
 */
@Data
public class KerberosIdentity {

    public static final String KEYTAB = "keytab";
    public static final String PASSWORD = "password";
    public static final String CLUSTER_SECRET = "cluster-secret";
    public static final String MANAGED = "managed";
    public static final Set<String> SOURCES = Set.of(KEYTAB, PASSWORD, CLUSTER_SECRET, MANAGED);
    /** {@code content} of a {@value #CLUSTER_SECRET} identity (lot K3). */
    public static final String CONTENT_KEYTAB = "keytab";
    public static final String CONTENT_DELEGATION_TOKEN = "delegation-token";

    private String id;
    private String tenantId;
    private String projectId;
    private String name;
    /**
     * {@code name[/instance]@REALM} as written, for the sources keytab, password and cluster-secret. Null in the row of a
     * {@value #MANAGED} identity: {@code run/<projectId>@<realm of the managed KDC>} is set at the read, so that a KDC
     * recreated under another realm never leaves a stale principal.
     */
    private String principal;
    /** A DECLARED realm of the tenant; null for {@value #MANAGED}. */
    private String realmId;
    private String source;
    private String secretId;
    private String infrastructureId;
    private String secretName;
    private String secretKey;
    private String content;
    /** Observed in the keytab ({@value #KEYTAB}), declared ({@value #CLUSTER_SECRET}). */
    private Integer kvno;
    private List<String> enctypesObserved;
    private Instant kvnoObservedAt;
    /** Declared, displayed only: graal does not enforce it. */
    private Instant expiresAt;
    private String owner;
    private Instant created;
    private Instant updated;
}
