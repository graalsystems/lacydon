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
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;
import org.springframework.web.server.NotAcceptableStatusException;
import org.springframework.web.server.UnsupportedMediaTypeStatusException;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Le <strong>repli du contrat</strong> : toute operation de {@code merged.yaml} qu'aucun routeur
 * ne sert repond <strong>501 {@code feature_disabled}</strong>, jamais 404 ni 405.
 *
 * <h2>Le probleme</h2>
 * <p>La regle 2 de {@code CLAUDE.md} promet qu'une fonction coupee repond 501. Elle n'etait tenue
 * que pour les ports sans adaptateur ({@link DisabledAdapters}) : une operation du contrat que
 * <em>aucun</em> {@code RouterFunction} ne declare — ou dont le module REST est coupe par son
 * drapeau {@code graal.<service>.rest-api.enabled} — tombait dans le 404 generique de WebFlux
 * (la revue du 2026-09-27 en comptait au moins 53 sur 342, §7). Un 404 dit « cette ressource
 * n'existe pas » : le client genere depuis le contrat le traite comme une erreur metier.</p>
 *
 * <h2>Le mecanisme</h2>
 * <p>Un {@link RouterFunctionMapping} a part, qui ne connait QUE les operations du contrat, et
 * qui passe apres les routeurs de l'application ({@code RouterFunctionMapping} de WebFlux, ordre
 * {@code -1}) et les controleurs annotes (ordre {@code 0}), mais avant les ressources statiques
 * ({@code LOWEST_PRECEDENCE - 1}, qui rendraient leur propre 404). Il ne prend donc la main que
 * lorsqu'aucun routeur n'a repondu : ajouter un routeur a une operation le fait taire sans rien
 * toucher ici.</p>
 *
 * <p>Il n'est PAS un bean {@code RouterFunction} : le mapping de WebFlux compose tous les beans de
 * ce type dans un ordre qui ne garantirait pas que le repli passe en dernier.</p>
 *
 * <p>Ce qu'il ne couvre pas, a dessein : un chemin hors contrat reste un 404 (il n'existe pas), et
 * la chaine de securite passe AVANT lui (une requete sans jeton reste un 401). L'inventaire des
 * operations qui aboutissent ici avec les drapeaux par defaut est fige par
 * {@code OpenApiContractCoverageTest} (module {@code app}) : il ne peut que baisser.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class ContractFallbackRouting {

    /** Apres les routeurs (-1) et les controleurs (0) ; avant les ressources statiques. */
    public static final int ORDER = 10;

    @Bean
    public ContractFallbackHandlerMapping contractFallbackHandlerMapping(ServerCodecConfigurer codecs) {
        List<ContractOperations.Operation> operations = ContractOperations.load();
        ContractFallbackHandlerMapping mapping = new ContractFallbackHandlerMapping(routes(operations), operations);
        mapping.setOrder(ORDER);
        mapping.setMessageReaders(codecs.getReaders());
        log.info("Repli du contrat : {} operations de {} repondent 501 feature_disabled si aucun routeur ne les sert",
                operations.size(), ContractOperations.RESOURCE);
        return mapping;
    }

    static RouterFunction<ServerResponse> routes(List<ContractOperations.Operation> operations) {
        RouterFunctions.Builder builder = RouterFunctions.route();
        for (ContractOperations.Operation operation : operations) {
            builder.route(RequestPredicates.method(operation.method())
                            .and(RequestPredicates.path(operation.route()))
                            .and(operation.queryPredicate()),
                    request -> {
                        // Un corps d'un type que le contrat ne declare pas : 415, pas « fonction coupee »
                        // (prod, 2026-10-30 : `PATCH …/experiments/{e}/runs/{r}` en `application/json`
                        // au lieu de `application/json-patch+json` rendait 501 `updateExperimentRun`).
                        if (!operation.acceptsBody(request.headers().contentType())) {
                            return Mono.error(new UnsupportedMediaTypeStatusException(request.headers().contentType().orElse(null),
                                    operation.requestContentTypes(), operation.method()));
                        }
                        return operation.accepts(request.headers().accept())
                                ? Mono.error(new FeatureDisabledException(operation.operationId()))
                                // Aucun routeur ne sert un type que le contrat n'offre pas : 406, pas
                                // « fonction coupee » (Accept `instancetype+json` au lieu de
                                // `instance-type+json` rendait 501, dev, 2026-10-23).
                                : Mono.error(new NotAcceptableStatusException(operation.responseContentTypes()));
                    });
        }
        return builder.build();
    }

    /** Un type a part, pour que les tests distinguent le repli des routeurs de l'application. */
    public static final class ContractFallbackHandlerMapping extends RouterFunctionMapping {

        private final List<ContractOperations.Operation> operations;

        ContractFallbackHandlerMapping(RouterFunction<?> routerFunction, List<ContractOperations.Operation> operations) {
            super(routerFunction);
            this.operations = operations;
        }

        public List<ContractOperations.Operation> getOperations() {
            return this.operations;
        }
    }
}
