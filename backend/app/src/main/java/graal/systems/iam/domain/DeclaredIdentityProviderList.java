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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * The identity providers the deployment declares (ADR 0129). On its own, without dependencies: the reconciler writes
 * them through {@link IdentityProviderManager}, which must know them to refuse everybody else.
 */
@Component
public class DeclaredIdentityProviderList {

    private final List<DeclaredIdentityProviders.Declared> entries;

    @Autowired
    public DeclaredIdentityProviderList(@Value("${graal.iam.declared-identity-providers:}") String declared) {
        this.entries = DeclaredIdentityProviders.parse(declared);
    }

    public List<DeclaredIdentityProviders.Declared> entries() {
        return this.entries;
    }

    /** True if an entry names this provider of the tenant; the tenant is designated by id or by name. */
    public boolean declares(Tenant tenant, String providerName) {
        return this.entries.stream().anyMatch(e -> e.name().equals(providerName)
                && (Objects.equals(e.tenant(), tenant.getId()) || Objects.equals(e.tenant(), tenant.getName())));
    }
}
