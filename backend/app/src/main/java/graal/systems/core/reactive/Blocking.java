package graal.systems.core.reactive;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Collection;
import java.util.concurrent.Callable;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Un appel <strong>bloquant</strong> (Feign, client Kubernetes, admin Keycloak, S3) rendu à une
 * chaîne réactive, sur un fil qui a le droit de bloquer.
 *
 * <h2>Pourquoi ce type existe, et ce qu'il a coûté de ne pas l'avoir</h2>
 *
 * <p>{@code Mono.fromCallable(…)} exécute son {@link Callable} <strong>sur le fil qui
 * s'abonne</strong>. Dans une application WebFlux, ce fil est une boucle d'événements : soit
 * {@code reactor-http-nio-*} (le serveur), soit {@code reactor-tcp-nio-*} (la connexion R2DBC, dès
 * que la chaîne vient d'une requête SQL). Y bloquer ne ralentit pas un appel : ça arrête
 * <strong>tout ce que cette boucle sert</strong>.</p>
 *
 * <p>Et graal est un <strong>monolithe</strong> dont les adaptateurs {@code Remote*} parlaient à
 * {@code localhost} jusqu'au chantier C6 : leurs appels Feign étaient des <strong>auto-appels</strong>.
 * Bloquer la boucle revenait donc à empêcher le processus de servir la requête qu'il attendait
 * lui-même. Mesuré le 2026-09-27, sous la charge de la suite Playwright live :</p>
 *
 * <pre>
 * feign.RetryableException: Read timed out executing
 *     GET http://localhost:8080/api/v1/remote/users/00000000-0000-4000-8000-000000000001
 *   sur le fil [reactor-tcp-nio-15]
 * </pre>
 *
 * <p>La même requête, lancée depuis l'extérieur au même moment : <strong>200 en 70 ms</strong>. Le
 * défaut n'est donc visible qu'en concurrence, et il se présente comme un écran vide — la console
 * rendait son {@code <h1>} et rien dessous, sans message d'erreur. Quatre contrôles de la suite
 * live tombaient dessus, dont le login de l'acte 2.</p>
 *
 * <h2>Ce que ce type n'est pas</h2>
 *
 * <p>Ce n'est <strong>pas</strong> une autorisation de bloquer. C'est un aveu localisé : tant qu'un
 * client est bloquant (Kubernetes, admin Keycloak, S3), l'appel doit partir sur
 * {@link Schedulers#boundedElastic()}. Pour les appels de l'API à elle-même, la vraie correction —
 * un appel en processus direct — est faite depuis C6 : les ponts de {@code graal.systems.app.bridge}
 * appellent des ports réactifs et n'ont plus rien à déporter.</p>
 *
 * @see <a href="https://projectreactor.io/docs/core/release/reference/#faq.wrap-blocking">Reactor,
 *      « How do I wrap a synchronous, blocking call? »</a>
 */
public final class Blocking {

    private Blocking() {
    }

    /**
     * Le {@code Mono} d'un appel bloquant, abonné sur {@link Schedulers#boundedElastic()}.
     *
     * <p>Remplace {@code Mono.fromCallable(…)} partout où le corps bloque. Le
     * {@code subscribeOn} porte sur <strong>toute la chaîne en amont</strong> du point d'abonnement,
     * donc il est correct de l'appliquer ici et de chaîner {@code .map(…)} ensuite.</p>
     */
    public static <T> Mono<T> call(Callable<? extends T> appelBloquant) {
        return Mono.<T>fromCallable(appelBloquant).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Le {@code Flux} des éléments d'un appel bloquant qui rend une collection.
     *
     * <p>Préférable au {@code Blocking.call(…).flatMapMany(Flux::fromIterable)} écrit à la main, et
     * pas seulement pour la concision : un corps Feign vide rend {@code null},
     * {@code Flux.fromIterable(null)} lève alors un {@code NullPointerException}, alors qu'ici
     * {@code Mono.fromCallable} d'un {@code null} donne un {@code Mono} <strong>vide</strong> et
     * {@code flatMapIterable} n'est jamais appelé — le flux est vide, ce qui est la réponse
     * juste.</p>
     */
    public static <T> Flux<T> callMany(Callable<? extends Collection<T>> appelBloquant) {
        return Blocking.<Collection<T>>call(appelBloquant).flatMapIterable(collection -> collection);
    }
}
