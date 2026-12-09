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
 * Les routes HORS contrat d'un module coupe : 501 {@code feature_disabled}, pas 404.
 *
 * <p>Le repli du contrat ({@link ContractFallbackRouting}) ne connait que les operations de
 * {@code merged.yaml}, sous {@code /api/v1}. Deux modules servent aussi une route hors de ce
 * prefixe, que la console et les outils appellent : le websocket des notifications ({@code /push},
 * {@code web/apps/console/vite.config.ts}), le proxy MLflow, le relais des espaces de travail.
 * Leur drapeau a {@code false} retirait la route : 404, « cette ressource n'existe pas », alors que
 * la fonction existe et qu'elle est coupee (regle 2 de {@code CLAUDE.md}). Mesure par
 * {@code FeatureFlagsContractTest}, ligne {@code graal.notification.websocket} de
 * {@code flags/drapeaux.tsv}. La documentation du contrat ({@code /docs/v100.yaml} jusqu'au 2026-10-27)
 * n'est plus ici : ses trois routes sont au contrat ({@code /api/v1/docs…}, decision D3), et c'est le repli
 * du contrat qui leur repond 501 quand {@code graal.system.api-docs} est coupe.</p>
 *
 * <p>Chaque route ne répond que si son drapeau est coupé (même propriété que le {@code *Module}, cascade comprise) :
 * module actif, la vraie route répond, et celle-ci ne reconnaît rien. La chaîne de sécurité passe avant : sans
 * jeton, c'est toujours 401.</p>
 *
 * <p><strong>Décidé à l'exécution</strong> (chantier natif, ADR 0107, lot 2, 2026-11-05). Les trois routes étaient
 * des beans {@code @ConditionalOnProperty(havingValue = "false")}, que l'AOT de Spring aurait figés au build comme
 * les configurations qu'elles remplacent. Elles sont désormais toujours définies, et c'est leur RÉPONSE qui se décide
 * au démarrage, sur les drapeaux {@code @RuntimeFlag} des {@code *Module} ({@link RuntimeFlags}).</p>
 */
@Configuration(proxyBeanMethods = false)
public class DisabledRoutes {

    /** Le websocket des notifications ({@code notification/extensions/websocket}, {@code WebSocketConfig}). */
    @Bean
    public RouterFunction<ServerResponse> disabledPushRoute(Environment environment) {
        return whenOff(environment, "graal.notification.websocket.enabled", "/push");
    }

    /**
     * Le proxy MLflow ({@code system/api/mlflow}, {@code MlflowProxyConfig}). Le client {@code mlflow}
     * lit alors un 501, pas un 404 qui lui ferait croire l'experience absente et la recreer.
     */
    @Bean
    public RouterFunction<ServerResponse> disabledMlflowRoute(Environment environment) {
        return whenOff(environment, "graal.system.mlflow-proxy.enabled", "/mlflow/**");
    }

    /**
     * Les espaces de travail ({@code system/api/workspace}, ADR 0028), coupés par leur drapeau ou en
     * cascade par {@code graal.shared.kubernetes-core.enabled}. La console lit un 501, pas un 404.
     */
    @Bean
    public RouterFunction<ServerResponse> disabledWorkspaceRoute(Environment environment) {
        return whenOff(environment, "graal.system.workspace-proxy.enabled", "/api/w/**");
    }

    /** Une route qui ne reconnaît aucune requête : celle d'un drapeau actif, dont la vraie route répond. */
    static final RouterFunction<ServerResponse> NO_ROUTE = new RouterFunction<>() {
        @Override
        public Mono<org.springframework.web.reactive.function.server.HandlerFunction<ServerResponse>> route(
                org.springframework.web.reactive.function.server.ServerRequest request) {
            return Mono.empty();
        }

        @Override
        public String toString() {
            return "route 501 inactive : le drapeau est actif";
        }
    };

    /** La route 501 de ce drapeau à l'exécution s'il est coupé, sinon une route qui ne reconnaît rien. */
    static RouterFunction<ServerResponse> whenOff(Environment environment, String flagName, String pattern) {
        RuntimeFlags.Flag flag = RuntimeFlags.named(flagName);
        if (flag == null) {
            throw new IllegalStateException(flagName + " n'est pas un drapeau @RuntimeFlag des *Module");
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
