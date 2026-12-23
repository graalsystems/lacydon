package graal.systems.system.api.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * The workspace relay ({@link WorkspaceProxyFilter}, ADR 0028), mounted by
 * {@code WorkloadsModule} under the flag {@code graal.system.workspace-proxy.enabled}.
 *
 * <p>NOT {@code @Configuration}, like {@code MlflowProxyConfig}: the class is only loaded by
 * the module's {@code @Import}, and the package is excluded from the scan of
 * {@code graal.systems.system.api.RestApiConfig}. Otherwise the handler tests of {@code system}
 * would mount the filter without its dependencies.</p>
 */
public class WorkspaceProxyConfig {

    @Bean
    public WorkspaceProxyFilter workspaceProxyFilter(WorkspaceKeys keys, TenantManagerInputPort tenants,
                                                     WorkspaceManagerInputPort workspaces,
                                                     org.springframework.beans.factory.ObjectProvider<NamespaceUtils> namespaces,
                                                     @Value("${platform.workspace.upstream:http://%s.%s.svc:8080}") String upstream,
                                                     @Value("${platform.workspace.domain:}") String domain,
                                                     @Value("${public.urls.console:}") String consoleUrl,
                                                     graal.systems.system.adapter.SingleUseRepositoryAdapter singleUse,
                                                     graal.systems.system.port.WorkspaceActivityInputPort activity) {
        // ObjectProvider: flag decided at runtime (ADR 0107, lot 2), this configuration is always there, even when
        // shared.kubernetes-core (frozen condition) has removed NamespaceUtils; the filter is then neutralized by
        // RuntimeFlagGate (cascade) and never reads this field.
        WorkspaceProxyFilter filter = new WorkspaceProxyFilter(keys, tenants, workspaces, namespaces.getIfAvailable(), upstream, domain, singleUse, activity);
        // A navigation without a session on the host of a workspace is redirected to the console (2026-11-08).
        filter.setConsoleUrl(consoleUrl);
        return filter;
    }
}
