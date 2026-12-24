package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * The routes OUTSIDE the contract of a switched-off module: 501 {@code feature_disabled}, not 404.
 *
 * <p>The contract fallback ({@link ContractFallbackRouting}) only knows the operations of
 * {@code merged.yaml}, under {@code /api/v1}. Two modules also serve a route outside that
 * prefix, which the console and the tools call: the notifications websocket ({@code /push},
 * {@code web/apps/console/vite.config.ts}), the MLflow proxy, the workspace relay.
 * Their flag set to {@code false} removed the route: 404, "this resource does not exist", while
 * the feature exists and is switched off (rule 2 of {@code CLAUDE.md}). Measured by
 * {@code FeatureFlagsContractTest}, line {@code graal.notification.websocket} of
 * {@code flags/flags.tsv}. The contract documentation ({@code /docs/v100.yaml} until 2026-10-27)
 * is no longer here: its three routes are in the contract ({@code /api/v1/docs…}, decision D3), and it is the
 * contract fallback that answers them with 501 when {@code graal.system.api-docs} is switched off.</p>
 *
 * <p>Each route only answers if its flag is off (same property as the {@code *Module}, cascade included):
 * module active, the real route answers, and this one recognizes nothing. The security chain comes first:
 * without a token, it is still 401.</p>
 *
 * <p><strong>Decided at run time</strong> (native workstream, ADR 0107, lot 2, 2026-11-05). The three routes
 * were {@code @ConditionalOnProperty(havingValue = "false")} beans, which Spring AOT would have frozen at build
 * like the configurations they replace. They are now always defined, and it is their RESPONSE that is decided
 * at startup, on the {@code @RuntimeFlag} flags of the {@code *Module} ({@link RuntimeFlags}).</p>
 */
@Configuration(proxyBeanMethods = false)
public class DisabledRoutes {

    /** The notifications websocket ({@code notification/extensions/websocket}, {@code WebSocketConfig}). */
    @Bean
    public RouterFunction<ServerResponse> disabledPushRoute(Environment environment) {
        return whenOff(environment, "graal.notification.websocket.enabled", "/push");
    }

    /**
     * The MLflow proxy ({@code system/api/mlflow}, {@code MlflowProxyConfig}). The {@code mlflow} client
     * then reads a 501, not a 404 that would make it believe the experiment is absent and create it again.
     */
    @Bean
    public RouterFunction<ServerResponse> disabledMlflowRoute(Environment environment) {
        return whenOff(environment, "graal.system.mlflow-proxy.enabled", "/mlflow/**");
    }

    /**
     * The workspaces ({@code system/api/workspace}, ADR 0028), switched off by their flag or in
     * cascade by {@code graal.shared.kubernetes-core.enabled}. The console reads a 501, not a 404.
     */
    @Bean
    public RouterFunction<ServerResponse> disabledWorkspaceRoute(Environment environment) {
        return whenOff(environment, "graal.system.workspace-proxy.enabled", "/api/w/**");
    }

    /** A route that recognizes no request: that of an active flag, whose real route answers. */
    static final RouterFunction<ServerResponse> NO_ROUTE = new RouterFunction<>() {
        @Override
        public Mono<org.springframework.web.reactive.function.server.HandlerFunction<ServerResponse>> route(
                org.springframework.web.reactive.function.server.ServerRequest request) {
            return Mono.empty();
        }

        @Override
        public String toString() {
            return "501 route inactive: the flag is enabled";
        }
    };

    /** The run-time 501 route of this flag if it is off, otherwise a route that recognizes nothing. */
    static RouterFunction<ServerResponse> whenOff(Environment environment, String flagName, String pattern) {
        RuntimeFlags.Flag flag = RuntimeFlags.named(flagName);
        if (flag == null) {
            throw new IllegalStateException(flagName + " is not a @RuntimeFlag flag of the *Module classes");
        }
        return RuntimeFlags.disablingProperty(flag, environment) == null
                ? NO_ROUTE
                : disabled(pattern, DisabledModulePorts.Flag.feature(flag.name()));
    }

    static RouterFunction<ServerResponse> disabled(String pattern, String feature) {
        return RouterFunctions.route(RequestPredicates.path(pattern),
                request -> Mono.error(new FeatureDisabledException(feature)));
    }
}
