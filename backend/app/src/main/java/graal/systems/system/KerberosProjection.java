package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Map;

/**
 * ADR 0114, lot K2 (PR 3, a run's path): what reading a kerberized connection FOR A RUN
 * ({@code DataConnectionManager#internalFindConnections}) sets IN MEMORY on it, never written or returned
 * ({@code DataConnection#getKerberosProjection()}, transient, {@code @JsonIgnore}).
 *
 * <ul>
 *   <li>{@code identity}: the project Kerberos identity that the connection designates ({@code
 *   kerberos_identity_id},
 *       EXPLICIT identity), {@code null} for an earlier connection ({@code kerberos_principal} or
 *       {@code kerberos_managed}, IMPLICIT identity);</li>
 *   <li>{@code realm}: the realm of the explicit identity — declared ({@code s_system.kerberos_realm}) or
 *   projection of
 *       the managed KDC ({@link KerberosRealm#isManaged()}); {@code null} for an implicit identity (its realm
 *       is that of
 *       {@code kerberos_principal}, its KDCs those of {@code kerberos_kdcs});</li>
 *   <li>{@code serviceRealms}: the realms of the SERVICE principals of the connection, when it is not the
 *   identity's
 *       realm, resolved by (tenant, name) among the declared realms and that of the managed KDC — a service
 *       of an unknown
 *       realm is not there (the run knows neither its KDC nor its path: the log says so).</li>
 * </ul>
 *
 * <p>No secret: {@code identity.secretId} names the secret (keytab or password), which is only opened at launch
 * under the job's IDENTITY ({@code LowCodeSecrets#kerberosSecret}).</p>
 */
public record KerberosProjection(KerberosIdentity identity, KerberosRealm realm, List<KerberosRealm> serviceRealms) {

    public KerberosProjection {
        serviceRealms = serviceRealms == null ? List.of() : List.copyOf(serviceRealms);
    }

    /** An identity designated by {@code kerberos_identity_id}. */
    public boolean explicit() {
        return this.identity != null;
    }

    /** The source of the key: {@code keytab}, {@code password}, {@code managed}; {@code null} for an implicit identity. */
    public String source() {
        return this.identity == null ? null : this.identity.getSource();
    }

    public boolean password() {
        return KerberosIdentity.PASSWORD.equals(source());
    }

    /**
     * ADR 0114, lot K3: the key (keytab or tokens) stays in a Secret of the namespace of the identity's
     * infrastructure,
     * never read by graal; mounted by the kubelet into a platform container.
     */
    public boolean clusterSecret() {
        return KerberosIdentity.CLUSTER_SECRET.equals(source());
    }

    /** Lot K3b: Hadoop delegation tokens supplied by the customer — no {@code kinit}, no sidecar, no {@code krb5.conf}. */
    public boolean delegationTokens() {
        return clusterSecret() && KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(this.identity.getContent());
    }

    /** The realms to render into {@code krb5.conf} in addition to that of the identity, by name. */
    public Map<String, KerberosRealm> serviceRealmsByName() {
        Map<String, KerberosRealm> out = new java.util.LinkedHashMap<>();
        this.serviceRealms.forEach(r -> out.putIfAbsent(r.getName(), r));
        return out;
    }

    @Override
    public String toString() {
        return "KerberosProjection[identity=" + (this.identity == null ? null : this.identity.getId())
                + ", realm=" + (this.realm == null ? null : this.realm.getName())
                + ", serviceRealms=" + this.serviceRealms.stream().map(KerberosRealm::getName).toList() + "]";
    }
}
