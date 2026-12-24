package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.MfaPolicy;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.MfaAdministratorsAdapter;
import graal.systems.iam.adapter.RemoteMfaPolicyAdapter;
import graal.systems.iam.port.MfaPolicyManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * F8.8 (2026-10-11): enforcing two-factor authentication in the tenant's realm — {@code OFF},
 * {@code ADMINS} (the Tenant Administrators, directly or through a group) or {@code ALL}; method
 * {@code OTP} or {@code WEBAUTHN}. Read and change: {@code /tenant/admin}. The policy is read back
 * from the realm (no copy in the database), the permission comes BEFORE the shape.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MfaPolicyManager implements MfaPolicyManagerInputPort {

    private final RemoteMfaPolicyAdapter remoteMfaPolicyAdapter;
    private final MfaAdministratorsAdapter mfaAdministratorsAdapter;
    private final RbacService rbacService;

    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN, work);
    }

    @Override
    public Mono<MfaPolicy> findPolicy(Tenant tenant) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.remoteMfaPolicyAdapter.findPolicy(tenant)));
    }

    @Override
    public Mono<MfaPolicy> updatePolicy(Tenant tenant, MfaPolicy policy) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            MfaPolicy normalized;
            try {
                normalized = normalize(policy);
            } catch (IllegalArgumentException e) {
                return Mono.error(StandardErrorCodes.MFA_POLICY_INVALID.wrapAsException(e.getMessage()));
            }
            Mono<java.util.List<String>> administrators = MfaPolicy.ADMINS.equals(normalized.policy())
                    ? this.mfaAdministratorsAdapter.findAdministratorAccounts(tenant).collectList()
                    : Mono.just(java.util.List.of());
            return administrators
                    .flatMap(accounts -> this.remoteMfaPolicyAdapter.applyPolicy(tenant, normalized, accounts))
                    .then(Mono.defer(() -> this.remoteMfaPolicyAdapter.findPolicy(tenant)));
        }));
    }

    static MfaPolicy normalize(MfaPolicy policy) {
        if (policy == null || policy.policy() == null || policy.policy().isBlank()) {
            throw new IllegalArgumentException("policy is required (OFF, ADMINS or ALL)");
        }
        String value = policy.policy().trim().toUpperCase(Locale.ROOT);
        if (!MfaPolicy.POLICIES.contains(value)) {
            throw new IllegalArgumentException("policy must be OFF, ADMINS or ALL");
        }
        if (MfaPolicy.OFF.equals(value)) {
            return MfaPolicy.off();
        }
        String method = policy.method() == null || policy.method().isBlank() ? MfaPolicy.OTP : policy.method().trim().toUpperCase(Locale.ROOT);
        if (!MfaPolicy.METHODS.contains(method)) {
            throw new IllegalArgumentException("method must be OTP or WEBAUTHN");
        }
        return new MfaPolicy(value, method, null);
    }

    @Override
    public Mono<Void> resyncAdministrators(Tenant tenant) {
        return applyToAdministrators(tenant)
                .onErrorResume(e -> {
                    log.warn("Resync of two-factor authentication for the administrators of {} not done ({})", tenant.getId(),
                            e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    /** {@link #resyncAdministrators} for a caller that retries: the failure is its to see. */
    Mono<Void> applyToAdministrators(Tenant tenant) {
        return this.remoteMfaPolicyAdapter.findPolicy(tenant)
                .filter(current -> MfaPolicy.ADMINS.equals(current.policy()))
                .flatMap(current -> this.mfaAdministratorsAdapter.findAdministratorAccounts(tenant).collectList()
                        .flatMap(accounts -> this.remoteMfaPolicyAdapter.applyPolicy(tenant, current, accounts)))
                .then();
    }
}
