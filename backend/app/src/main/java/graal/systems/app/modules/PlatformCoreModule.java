package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * <strong>platform-core</strong> module — the foundation: shared Jackson, REST security, RBAC, R2DBC/Liquibase,
 * Kubernetes client, public IPs, vault.
 *
 * <p>Step 2 of the anti-breakage order of the plan: configurations are no longer discovered by
 * auto-configuration, they are <strong>imported explicitly</strong>, one by one. The list
 * below IS the flag table: one line = one configuration = one
 * {@code graal.<service>.<module>.enabled} property. Setting the property to {@code false} removes the
 * configuration from the context. The contract stays stable: a route whose adapter is absent
 * answers <strong>501 {@code feature_disabled}</strong>, never 404 — see
 * {@code graal.systems.app.disabled}. Exception since 2026-11-04 (ADR 0107): an
 * inner class under {@link RuntimeFlag} keeps its configuration in the context, and it is
 * {@code RuntimeFlagGate} that neutralizes at startup what it serves (routes, web filters, ports) — same
 * 501.</p>
 *
 * <p>Reference inventory: {@code backend/FLAGS.md}. This module carries 9: 3 under a
 * flag ({@code kubernetes-core}, {@code public-ips}, {@code vault-adapter}), and 6 imported without a flag —
 * {@code RbacSecurityConfiguration}, {@code RestApiSecurityConfig}, and since 2026-11-05 the foundation
 * ({@code SharedCommonConfig}, {@code ProtectedLiquibaseConfiguration}, {@code R2dbcConfiguration},
 * {@code NettyConfiguration}: ADR 0107, lot 6).</p>
 *
 * <p><strong>Why some configurations have no flag</strong> (C7, 2026-09-28): they
 * define NO bean (at most a {@code @PostConstruct} that registers BouncyCastle). Their
 * flag set to {@code false} switched nothing off and no operation could answer 501: it was
 * a switch that lies. {@code FeatureFlagsContractTest#everyFlagCutsSomething} now
 * refuses a flag whose configuration is empty. They remain imported: their module
 * carries the ports and models that the others need.</p>
 */
@Configuration(proxyBeanMethods = false)
@Import({
        // The foundation, imported WITHOUT a flag (decision of 2026-11-05, ADR 0107 lot 6): shared.common (when off,
        // nothing started), shared.jdbc-core (the database connection; when off, Boot replaced it with its own) and
        // shared.netty-common (the Netty access log, no operation) were not features to switch off.
        graal.systems.common.SharedCommonConfig.class,
        graal.systems.jdbc.r2dbc.ProtectedLiquibaseConfiguration.class,
        graal.systems.jdbc.r2dbc.R2dbcConfiguration.class,
        graal.systems.netty.NettyConfiguration.class,
        PlatformCoreModule.SharedKubernetesCore.class,
        PlatformCoreModule.SharedPublicIps.class,
        graal.systems.security.rbac.RbacSecurityConfiguration.class,
        graal.systems.rest.security.RestApiSecurityConfig.class,
        PlatformCoreModule.SharedVaultAdapter.class
})
public class PlatformCoreModule {

    /** shared/kubernetes-core — graal.systems.k8s.CoreKubernetesConfig — flag graal.shared.kubernetes-core.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.kubernetes-core.enabled")
    @Import(graal.systems.k8s.CoreKubernetesConfig.class)
    public static class SharedKubernetesCore {
    }

    /** shared/public-ips — graal.systems.network.PublicIpServiceManagerConfiguration — flag graal.shared.public-ips.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.public-ips.enabled")
    @Import(graal.systems.network.PublicIpServiceManagerConfiguration.class)
    public static class SharedPublicIps {
    }

    /** shared/vault-adapter — graal.systems.vault.VaultConfiguration — flag graal.shared.vault-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.vault-adapter.enabled")
    @Import(graal.systems.vault.VaultConfiguration.class)
    public static class SharedVaultAdapter {
    }
}
