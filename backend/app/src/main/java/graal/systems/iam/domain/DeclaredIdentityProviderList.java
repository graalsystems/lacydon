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
import graal.systems.iam.IdentityProvider;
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
        return this.entries.stream().anyMatch(e -> names(e, tenant, providerName));
    }

    /** True if an entry names this provider AND is of its type: the reconciler leaves a provider of another type alone. */
    public boolean describes(Tenant tenant, IdentityProvider provider) {
        return this.entries.stream().anyMatch(e -> names(e, tenant, provider.getName()) && e.type().equals(provider.getType()));
    }

    private static boolean names(DeclaredIdentityProviders.Declared entry, Tenant tenant, String providerName) {
        return entry.name().equals(providerName)
                && (Objects.equals(entry.tenant(), tenant.getId()) || Objects.equals(entry.tenant(), tenant.getName()));
    }
}
