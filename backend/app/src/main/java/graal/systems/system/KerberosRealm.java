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
import java.util.Map;

/**
 * A Kerberos realm DECLARED by a tenant (ADR 0114, lot K2, {@code s_system.kerberos_realm}): a KDC the tenant runs (Active
 * Directory, MIT, FreeIPA) that its runs reach, with its encryption types, the hosts and DNS suffixes of its services
 * ({@code domain_realm}), its trust paths ({@code capaths}) and its ticket lifetimes. The key is (tenant, name), never the
 * name alone: two tenants may declare the same realm with different KDCs.
 *
 * <p>The realm of the MANAGED KDC of the tenant is not a row: it is a projection ({@link #isManaged()}, id of the KDC), read
 * only, changed by {@code /kerberos/kdc}. No secret here.</p>
 */
@Data
public class KerberosRealm {

    /** The encryption types a run asks when the realm names none: AES with SHA-1, as {@code Krb5Conf.AES}. */
    public static final List<String> DEFAULT_ENCTYPES = List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96");
    /** The only encryption types a realm accepts (ADR 0114: AES only, never RC4 nor DES). */
    public static final List<String> AES = List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96",
            "aes256-cts-hmac-sha384-192", "aes128-cts-hmac-sha256-128");
    /** Seconds: the floor of a lifetime (the Active Directory floor of 120 s, plus the margin of renewal of 240 s). */
    public static final int MIN_LIFETIME = 300;
    public static final int MAX_KDCS = 5;

    private String id;
    private String tenantId;
    private String name;
    /** {@code host[:port]}, lower case, 1 to {@value #MAX_KDCS}. */
    private List<String> kdcs;
    /** Null or empty: {@link #DEFAULT_ENCTYPES}. */
    private List<String> enctypes;
    /** Hosts ({@code host}) and DNS suffixes ({@code .suffix}). */
    private List<String> domainRealm;
    /** Target realm → intermediate realm, or {@code .} for a direct trust. */
    private Map<String, String> capaths;
    private Integer ticketLifetime;
    private Integer renewLifetime;
    private String description;
    private String owner;
    private Instant created;
    private Instant updated;
    /** The projection of the managed KDC of the tenant: never persisted, never written by a caller. */
    private boolean managed;

    /** The encryption types a run of this realm asks: those declared, or {@link #DEFAULT_ENCTYPES}. */
    public List<String> effectiveEnctypes() {
        return this.enctypes == null || this.enctypes.isEmpty() ? DEFAULT_ENCTYPES : this.enctypes;
    }
}
