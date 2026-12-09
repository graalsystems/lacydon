package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.FeatureDisabledException;
import graal.systems.support.ClientError;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.port.ClientErrorInputPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Les erreurs de la console, rapportées à l'API du déploiement (2026-10-19, chantier P2 « erreurs client »).
 *
 * <h2>Ce qui en est fait</h2>
 * <p>Une ligne WARN par rapport, en {@code clé=valeur} sur une seule ligne (les retours à la ligne de la
 * pile sont échappés : un rapport ne peut pas forger une fausse ligne de journal), et le compteur
 * Micrometer {@code graal.client.errors} (étiquette {@code kind}, quatre valeurs). <strong>Aucune
 * écriture en base, aucun envoi à un tiers</strong> : la promesse « aucune télémétrie » du site reste
 * vraie — rien ne part chez l'éditeur, le journal reste dans le cluster de l'exploitant.</p>
 *
 * <h2>Bornes</h2>
 * <ul>
 *   <li>débit : {@code graal.client-errors.max-per-minute} (défaut {@value #DEFAULT_MAX_PER_MINUTE}) par
 *       appelant (locataire + identifiant du jeton), fenêtre fixe d'une minute, PAR RÉPLIQUE (comme
 *       {@code PublicPostRateLimit}) ; au-delà, 429 ;</li>
 *   <li>champs : {@code message} tronqué à {@value #MAX_MESSAGE}, {@code stack} à {@value #MAX_STACK},
 *       {@code userAgent} à {@value #MAX_USER_AGENT} caractères ; {@code route} est un CHEMIN (coupé au
 *       premier {@code ?} ou {@code #}, {@value #MAX_ROUTE} au plus) ; les query strings et fragments des
 *       URL citées par le message ou la pile sont retirés (un jeton, un terme de recherche) ;</li>
 *   <li>{@code traceId} et {@code release} : un format fermé, sinon 400.</li>
 * </ul>
 *
 * <p>Interrupteur {@code graal.client-errors.enabled} (défaut vrai) : coupé, {@link #admit} lève
 * {@link FeatureDisabledException} — 501 {@code feature_disabled}, jamais 404.</p>
 */
@Slf4j
@Component
public class ClientErrorManager implements ClientErrorInputPort {

    public static final String FEATURE = "client-errors";
    public static final String METRIC = "graal.client.errors";
    public static final String REJECTED_METRIC = "graal.client.errors.rejected";
    public static final int DEFAULT_MAX_PER_MINUTE = 30;
    static final int MAX_MESSAGE = 1000;
    static final int MAX_STACK = 8000;
    static final int MAX_USER_AGENT = 512;
    static final int MAX_ROUTE = 256;

    private static final Pattern TRACE_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Pattern RELEASE = Pattern.compile("^[A-Za-z0-9._+-]{1,64}$");
    /**
     * Une query string ou un fragment collé à un mot ({@code https://h/a.js?v=1:12:34},
     * {@code /api/v1/search?q=paie}) : retiré, en gardant le {@code :ligne:colonne} d'un cadre de pile.
     */
    private static final Pattern QUERY = Pattern.compile("(?<=[\\w/.\\-~%])[?#][^\\s'\"()<>\\[\\]]+?((?::\\d+){1,2})?(?=[\\s'\"()<>\\[\\]]|$)");
    /** Caractères de contrôle hors saut de ligne et tabulation. */
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");

    private final boolean enabled;
    private final int maxPerMinute;
    private final Cache<String, AtomicInteger> attempts;
    private final MeterRegistry registry;

    public ClientErrorManager(@Value("${graal.client-errors.enabled:true}") boolean enabled,
                              @Value("${graal.client-errors.max-per-minute:" + DEFAULT_MAX_PER_MINUTE + "}") int maxPerMinute,
                              ObjectProvider<MeterRegistry> registry) {
        this.enabled = enabled;
        this.maxPerMinute = maxPerMinute;
        this.attempts = CacheBuilder.newBuilder()
                .expireAfterWrite(1, TimeUnit.MINUTES)
                .maximumSize(100_000)
                .build();
        this.registry = registry.getIfAvailable();
    }

    @Override
    public Mono<Boolean> admit(String tenantId, String principalId) {
        if (!this.enabled) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        String key = tenantId + "/" + principalId;
        AtomicInteger counter;
        try {
            counter = this.attempts.get(key, AtomicInteger::new);
        } catch (ExecutionException e) {
            counter = new AtomicInteger();
        }
        boolean admitted = counter.incrementAndGet() <= this.maxPerMinute;
        if (!admitted) {
            rejected(Rejection.RATE_LIMITED);
            // Une ligne par fenêtre, pas une par rapport refusé : c'est le journal qu'on protège.
            if (counter.get() == this.maxPerMinute + 1) {
                log.warn("client-error rate-limited tenant={} principal={} max-per-minute={}", tenantId, principalId, this.maxPerMinute);
            }
        }
        return Mono.just(admitted);
    }

    @Override
    public Mono<Void> report(String tenantId, String principalId, ClientError error) {
        return Mono.fromRunnable(() -> {
            ClientError clean = sanitize(error);
            ClientError.Kind kind = ClientError.Kind.fromWire(clean.kind()).orElseThrow();
            log.warn("client-error kind={} tenant={} principal={} route=\"{}\" release=\"{}\" traceId={} userAgent=\"{}\" message=\"{}\" stack=\"{}\"",
                    kind.wire(), tenantId, principalId, escape(clean.route()), escape(clean.release()),
                    clean.traceId() == null ? "-" : clean.traceId(), escape(clean.userAgent()),
                    escape(clean.message()), escape(clean.stack()));
            if (this.registry != null) {
                Counter.builder(METRIC).description("Erreurs rapportées par la console (POST /client-errors)")
                        .tag("kind", kind.wire()).register(this.registry).increment();
            }
        });
    }

    @Override
    public void rejected(Rejection reason) {
        if (this.registry != null) {
            Counter.builder(REJECTED_METRIC).description("Rapports d'erreur de la console refusés (POST /client-errors)")
                    .tag("reason", reason.wire()).register(this.registry).increment();
        }
    }

    /**
     * Le rapport tel qu'il sera journalisé, ou {@code CLIENT_ERROR_INVALID} (400, et le refus compté).
     * Visible pour les tests.
     */
    ClientError sanitize(ClientError error) {
        String kind = error.kind();
        if (kind == null || ClientError.Kind.fromWire(kind).isEmpty()) {
            throw invalid("kind must be one of render, query, mutation, other");
        }
        String message = clip(stripQueries(clean(error.message())), MAX_MESSAGE);
        if (message == null || message.isBlank()) {
            throw invalid("message is mandatory");
        }
        String route = route(error.route());
        String traceId = blankToNull(error.traceId());
        if (traceId != null && !TRACE_ID.matcher(traceId).matches()) {
            throw invalid("traceId is malformed");
        }
        String release = blankToNull(error.release());
        if (release != null && !RELEASE.matcher(release).matches()) {
            throw invalid("release is malformed");
        }
        return new ClientError(kind, message, clip(stripQueries(clean(error.stack())), MAX_STACK), route,
                clip(blankToNull(clean(error.userAgent())), MAX_USER_AGENT), traceId, release);
    }

    private RuntimeException invalid(String why) {
        rejected(Rejection.INVALID);
        return StandardErrorCodes.CLIENT_ERROR_INVALID.wrapAsException(why);
    }

    /** Un chemin de la console, sans query string ni fragment ; autre chose qu'un chemin → 400. */
    private String route(String value) {
        String route = blankToNull(clean(value));
        if (route == null) {
            return null;
        }
        int cut = indexOfAny(route, '?', '#');
        if (cut >= 0) {
            route = route.substring(0, cut);
        }
        if (!route.startsWith("/") || route.startsWith("//") || route.chars().anyMatch(Character::isWhitespace)) {
            throw invalid("route must be a path");
        }
        return clip(route, MAX_ROUTE);
    }

    private static int indexOfAny(String value, char... chars) {
        int found = -1;
        for (char c : chars) {
            int i = value.indexOf(c);
            if (i >= 0 && (found < 0 || i < found)) {
                found = i;
            }
        }
        return found;
    }

    static String stripQueries(String value) {
        return value == null ? null : QUERY.matcher(value).replaceAll("$1");
    }

    private static String clean(String value) {
        return value == null ? null : CONTROL.matcher(value).replaceAll(" ");
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "…";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** Une valeur sur UNE ligne du journal : antislash, guillemet et sauts de ligne échappés. */
    static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
    }
}
