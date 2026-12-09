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
 * Le relais des espaces de travail ({@link WorkspaceProxyFilter}, ADR 0028), monté par
 * {@code WorkloadsModule} sous le drapeau {@code graal.system.workspace-proxy.enabled}.
 *
 * <p>PAS {@code @Configuration}, comme {@code MlflowProxyConfig} : la classe n'est chargée que par
 * l'{@code @Import} du module, et le paquet est exclu du balayage de
 * {@code graal.systems.system.api.RestApiConfig}. Sinon les tests de handlers de {@code system}
 * monteraient le filtre sans ses dépendances.</p>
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
        // ObjectProvider : drapeau decide a l'execution (ADR 0107, lot 2), cette configuration est toujours la, meme
        // quand shared.kubernetes-core (condition figee) a retire NamespaceUtils ; le filtre est alors neutralise par
        // RuntimeFlagGate (cascade) et ne lit jamais ce champ.
        WorkspaceProxyFilter filter = new WorkspaceProxyFilter(keys, tenants, workspaces, namespaces.getIfAvailable(), upstream, domain, singleUse, activity);
        // Une navigation sans session sur l'hôte d'un espace est renvoyée vers la console (2026-11-08).
        filter.setConsoleUrl(consoleUrl);
        return filter;
    }
}
