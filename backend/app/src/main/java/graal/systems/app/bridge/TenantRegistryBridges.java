package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The tenant registry, read IN MEMORY.
 *
 * <h2>The recursion this removes</h2>
 * <p>Eight modules each declare their own {@code TenantRegistryAdapter} interface, and the
 * eight had only one implementation: an HTTP call {@code GET /api/v1/tenants/&lt;id&gt;} to
 * the neighboring {@code tenant-api} service. In a monolith, that neighbor is oneself.</p>
 *
 * <p>Now the security chain resolves the token's tenant through
 * {@code TenantManagerInputPort::findTenantById} — hence through this adapter — on EVERY authenticated
 * request. The result, measured on 2026-09-25 by starting the image against a real Keycloak:</p>
 * <pre>
 *   GET /api/v1/tenants            (valid platform-admin token)
 *     -&gt; security chain -&gt; Feign GET /api/v1/tenants/graal-admin  (on itself)
 *        -&gt; security chain -&gt; Feign GET /api/v1/tenants/graal-admin
 *           -&gt; ... until connections are exhausted
 *   "GET /api/v1/tenants" 500 in 60451 ms   (Read timed out)
 * </pre>
 * <p>Before the OIDC interceptors of the Feign clients were plugged in, the internal call
 * went out WITHOUT a token: it failed with 401 on the first round. The recursion was therefore hidden
 * by another failure, and the visible symptom was an immediate 500 instead of a 500 after 60 s.
 * In both cases: <strong>no authenticated request could succeed</strong>.</p>
 *
 * <h2>What this file does</h2>
 * <p>The eight {@code remote-tenant-registry} extensions were first switched off by flag, then
 * removed along with their flags (workstream C3, 2026-09-27). The eight bridges below are
 * now the only implementation of these ports: they delegate to the R2DBC adapter of the {@code tenant}
 * module — the source of truth, the one that really reads the {@code s_tenant.tenant} table.
 * An in-memory call, without a token to present to oneself, without a network round trip.</p>
 *
 * <p>It was the first slice of step S6 of the plan (replacing the 57 Feign clients with
 * in-process bridges), done first because it was the only one on the path of ALL
 * requests. Workstream C6 (2026-09-27) did the rest: {@link IamBridges},
 * {@link NotificationBridges}, {@link BillingBridges}, {@link MetaBridges}, {@link FirewallBridges}.</p>
 *
 * <h2>One accepted difference in behavior</h2>
 * <p>The remote adapter translated a 4xx into {@code TENANT_NOT_FOUND}. The R2DBC adapter returns
 * an empty {@code Mono}. For an unknown tenant on an authenticated route, the response therefore goes
 * from 500 to 401 — which is both more correct and less talkative: the API no longer tells a
 * token bearer whether a tenant identifier exists.</p>
 */
@Configuration(proxyBeanMethods = false)
public class TenantRegistryBridges {

    /** The registry that reads the database. All the bridges below delegate to it. */
    private final graal.systems.tenant.adapter.TenantRegistryAdapter source;

    public TenantRegistryBridges(graal.systems.tenant.adapter.TenantRegistryAdapter source) {
        this.source = source;
    }

    @Bean
    public graal.systems.system.adapter.TenantRegistryAdapter systemTenantRegistryBridge() {
        return new graal.systems.system.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.meta.adapter.TenantRegistryAdapter metaTenantRegistryBridge() {
        return new graal.systems.meta.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.iam.adapter.TenantRegistryAdapter iamTenantRegistryBridge() {
        return new graal.systems.iam.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.code.adapter.TenantRegistryAdapter codeTenantRegistryBridge() {
        return new graal.systems.code.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.billing.adapter.TenantRegistryAdapter billingTenantRegistryBridge() {
        return new graal.systems.billing.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.notification.adapter.TenantRegistryAdapter notificationTenantRegistryBridge() {
        return new graal.systems.notification.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.firewall.adapter.TenantRegistryAdapter firewallTenantRegistryBridge() {
        return new graal.systems.firewall.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    /** The ai context (ADR 0080): read-only, like the others. */
    @Bean
    public graal.systems.ai.adapter.TenantRegistryAdapter aiTenantRegistryBridge() {
        return source::findTenantById;
    }

    /**
     * The only one of the eight that writes: support creates a tenant at sign-up. It goes through the domain, as
     * {@code POST /tenants} does (realm, row, storage, each undone if a later one fails), not to the table. Looked up
     * at call time: the domain depends on beans that resolve tenants through these bridges.
     */
    @Bean
    public graal.systems.support.adapter.TenantRegistryAdapter supportTenantRegistryBridge(
            ObjectProvider<graal.systems.tenant.port.TenantManagerInputPort> tenants) {
        return new graal.systems.support.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }

            @Override
            public Mono<Tenant> createTenant(Tenant tenant) {
                return tenants.getObject().createTenant(tenant);
            }

            @Override
            public Mono<Void> deleteTenant(String id) {
                return tenants.getObject().deleteTenantByTenantId(id).then();
            }
        };
    }
}
