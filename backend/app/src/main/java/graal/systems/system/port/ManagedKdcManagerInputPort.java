package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * The managed Kerberos KDC of a tenant (lot KG1). Every REST operation requires {@code /tenant/admin} on the tenant, checked
 * BEFORE the body is read; {@link #runIdentity} is the internal path of the runs (no right of its own: the job's identity
 * was checked by the caller).
 */
public interface ManagedKdcManagerInputPort {

    Mono<ManagedKdc> findKdc(Tenant tenant);

    Mono<ManagedKdc> createKdc(Tenant tenant, Mono<Map<String, Object>> body);

    /** Empty when the tenant has none. */
    Mono<Boolean> deleteKdc(Tenant tenant);

    Flux<ManagedKdcPrincipal> findPrincipals(Tenant tenant);

    /** {@code include_retired} (lot KG2c): the revoked user principals too ({@code retired: true}), to restore one. */
    default Flux<ManagedKdcPrincipal> findPrincipals(Tenant tenant, boolean includeRetired) {
        return findPrincipals(tenant);
    }

    /** A REVOKED user principal back in the KDC (lot KG2c), under {@code /tenant/admin} and the cap of 500. */
    Mono<ManagedKdcPrincipal> restorePrincipal(Tenant tenant, String principalId);

    /**
     * The ANONYMOUS HTTPS KDC proxy (MS-KKDCP, lot KG2c): {@code body} is a DER {@code KDC-PROXY-MESSAGE}, the reply one too.
     * {@code clientKey} is the client's bucket ({@code X-Real-IP}) for the rate.
     */
    Mono<byte[]> relay(String proxyId, String clientKey, byte[] body);

    /** The users deleted from Keycloak lose their principal (revoked); internal, on the leader, idempotent. */
    Mono<java.util.List<String>> reconcileDeletedUsers();

    /**
     * Lot DK1 (ADR 0125): every managed KDC follows the persons of its tenant — a principal created IN ADVANCE for each active
     * person (when {@code sso_users} is on), revoked when the person is deactivated, locked or removed, put back when it is
     * active again (never a revocation by the administrator); at most ONE patch of the KDC's Deployment per KDC and per
     * round. Internal, on the leader, idempotent. What changed, for the log ({@code tenant: +n -n ~n !n}).
     */
    default Mono<java.util.List<String>> syncDirectoryUsers() {
        return Mono.just(java.util.List.of());
    }

    Mono<ManagedKdcPrincipal> createPrincipal(Tenant tenant, Mono<Map<String, Object>> body);

    /** Empty when the principal does not exist. */
    Mono<Boolean> deletePrincipal(Tenant tenant, String principalId);

    Mono<ManagedKdcPrincipal> rotatePrincipal(Tenant tenant, String principalId);

    /** The MIT keytab of a SERVICE principal (a run principal: 400). */
    Mono<byte[]> keytab(Tenant tenant, String principalId);

    /**
     * {@code PATCH /kerberos/kdc} (lot KG2b): {@code sso_users} only, under {@code /tenant/admin}, the body read after the
     * right; a change is a rollout of the KDC (PKINIT on or off), without outage.
     */
    Mono<ManagedKdc> updateKdc(Tenant tenant, Mono<Map<String, Object>> body);

    /** What a workstation needs to ask the KDC for a ticket by PKINIT (lot KG2b); the caller is a human user of the tenant. */
    record ClientConfig(String realm, String kdc, String proxyUrl, String caPem, String krb5Conf, String principal) {
    }

    /** The certificate of 5 minutes of the CALLER (the principal comes from the token, never from the body). */
    record UserCertificate(String principal, String certificatePem, java.time.Instant notAfter) {
        @Override
        public String toString() {
            return "UserCertificate[principal=" + this.principal + ", notAfter=" + this.notAfter + "]";
        }
    }

    /** {@code GET /kerberos/kdc/me/client-config}. */
    Mono<ClientConfig> clientConfig(Tenant tenant);

    /**
     * {@code POST /kerberos/kdc/me/certificate}: the human user of the tenant's realm gets a certificate of 5 minutes for its
     * principal (created at the first call, frozen to its {@code sub}); a machine token: 403. The body is read after.
     */
    Mono<UserCertificate> issueCertificate(Tenant tenant, Mono<Map<String, Object>> body);

    // --- lot KG3: inter-realm trusts (the customer's AD towards the managed KDC) -------------------------------------------

    /** The ACTIVE trusts of the tenant's KDC, never a password; {@code /tenant/admin}. */
    Flux<graal.systems.system.ManagedKdcTrust> findTrusts(Tenant tenant);

    /** A trust and its password, returned ONCE (creation, rotation); {@code partnerKrb5Conf} for the clients of the partner. */
    record TrustSecret(graal.systems.system.ManagedKdcTrust trust, String trustPassword, String partnerKrb5Conf) {
        @Override
        public String toString() {
            return "TrustSecret[partner=" + (this.trust == null ? null : this.trust.getPartnerRealm())
                    + ", kvno=" + (this.trust == null ? null : this.trust.getKvno()) + "]";
        }
    }

    /**
     * {@code POST /kerberos/kdc/trusts} ({@code /tenant/admin}, the body read after the right): {@code partner_realm},
     * {@code direction} {@code in} (out/both: 501 {@code kerberos.trust.outbound}); the KDC patched (rolling update).
     */
    Mono<TrustSecret> createTrust(Tenant tenant, Mono<Map<String, Object>> body);

    /** Empty when the trust does not exist. */
    Mono<Boolean> deleteTrust(Tenant tenant, String trustId);

    /** kvno + 1, a new derived password returned once; {@code keep_previous} (default true) keeps kvno - 1 accepted. */
    Mono<TrustSecret> rotateTrust(Tenant tenant, String trustId, Mono<Map<String, Object>> body);

    /** True when the tenant has a managed KDC (no right checked: a yes/no for the validation of a connection). */
    Mono<Boolean> hasKdc(Tenant tenant);

    /**
     * The KDC of the tenant with its {@code host} (from its infrastructure, no call to the cluster), or empty; no right
     * checked, nothing created: what a run reads to name its realm and its KDC.
     */
    Mono<ManagedKdc> locate(Tenant tenant);

    /** What a run of the project receives: principal {@code run/<projectId>}, realm, KDC address, keytab (base64). */
    record RunIdentity(String principal, String realm, String kdc, String keytab) {
        @Override
        public String toString() {
            return "RunIdentity[principal=" + this.principal + ", kdc=" + this.kdc + "]";
        }
    }

    /**
     * The identity of the runs of a project: the principal {@code run/<projectId>} is created if missing (kind run, kvno 1),
     * the KDC is patched and awaited (at most 60 s, then 503 {@code KERBEROS_KDC_NOT_READY}); no KDC: 400
     * {@code KERBEROS_KDC_NOT_FOUND}.
     */
    Mono<RunIdentity> runIdentity(Tenant tenant, String projectId);
}
