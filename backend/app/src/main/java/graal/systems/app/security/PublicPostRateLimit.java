package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.net.InetAddresses;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * La limite de DÉBIT d'une route publique {@code POST} (sans jeton), mise en commun le 2026-10-06 (SEC-8) :
 * {@link DeviceRegistrationRateLimit} pour {@code POST /api/v1/devices} (ADR 0027), et
 * {@link TicketCreationRateLimit} pour {@code POST /api/v1/tickets}.
 *
 * <p>Fenêtre fixe d'une minute, {@code maxAttempts} tentatives par adresse, 429 avec {@code Retry-After: 60}
 * au-delà. L'adresse est <strong>{@code X-Real-IP}</strong>, que NGINX écrase avec l'adresse réelle — jamais
 * {@code X-Forwarded-For[0]}, fourni par l'appelant (règle 10). Sans {@code X-Real-IP}, un seul compartiment
 * « non identifiée » (le {@code ForwardedHeaderTransformer} réécrit l'adresse de connexion depuis
 * {@code X-Forwarded-For} avant les filtres : elle n'est pas fiable). Une IPv6 se compte par son /64, une IPv4
 * mappée comme l'IPv4. Un plafond global ({@code maxGlobalAttempts}) borne un balayage réparti ; seules les
 * tentatives admises par leur compartiment le consomment. Compteurs PAR RÉPLIQUE, assumé (audit R3.6).</p>
 */
@Slf4j
public abstract class PublicPostRateLimit implements WebFilter {

    private static final String GLOBAL = "*";
    static final String X_REAL_IP = "X-Real-IP";
    static final String UNIDENTIFIED = "non-identifiee";

    private final java.util.Set<String> paths;
    private final String path;
    private final int maxAttempts;
    private final int maxGlobalAttempts;
    private final Cache<String, AtomicInteger> attempts;
    /** À part : l'éviction par taille du cache des adresses ne doit jamais remettre le global à zéro. */
    private final Cache<String, AtomicInteger> global;

    protected PublicPostRateLimit(String path, int maxAttempts, int maxGlobalAttempts) {
        this(java.util.Set.of(path), maxAttempts, maxGlobalAttempts);
    }

    /**
     * Plusieurs routes, UN seul budget (compteurs partagés) : {@code POST /devices} et
     * {@code POST /edge/enroll} sont deux portes du même geste, l'enrôlement (ADR 0085 §7).
     */
    protected PublicPostRateLimit(java.util.Set<String> paths, int maxAttempts, int maxGlobalAttempts) {
        this.paths = paths;
        this.path = String.join(", ", new java.util.TreeSet<>(paths));
        this.maxAttempts = maxAttempts;
        this.maxGlobalAttempts = maxGlobalAttempts;
        this.attempts = CacheBuilder.newBuilder()
                .expireAfterWrite(1, TimeUnit.MINUTES)
                .maximumSize(100_000)
                .build();
        this.global = CacheBuilder.newBuilder().expireAfterWrite(1, TimeUnit.MINUTES).build();
    }

    static String clientKey(ServerHttpRequest request) {
        String realIp = StringUtils.trimToNull(request.getHeaders().getFirst(X_REAL_IP));
        if (realIp == null) {
            return UNIDENTIFIED;
        }
        return bucket(realIp);
    }

    /** L'adresse elle-même pour une IPv4, son /64 pour une IPv6 ; jamais de résolution DNS. */
    static String bucket(String address) {
        String literal = address.startsWith("[") && address.endsWith("]") ? address.substring(1, address.length() - 1) : address;
        if (!InetAddresses.isInetAddress(literal)) {
            return UNIDENTIFIED;
        }
        InetAddress parsed = InetAddresses.forString(literal);
        if (parsed instanceof Inet4Address) {
            return parsed.getHostAddress();
        }
        byte[] prefix = Arrays.copyOf(parsed.getAddress(), 16);
        Arrays.fill(prefix, 8, 16, (byte) 0);
        try {
            return InetAddress.getByAddress(prefix).getHostAddress() + "/64";
        } catch (UnknownHostException e) {
            return UNIDENTIFIED;
        }
    }

    private static AtomicInteger counter(Cache<String, AtomicInteger> cache, String key) {
        try {
            return cache.get(key, AtomicInteger::new);
        } catch (java.util.concurrent.ExecutionException e) {
            return new AtomicInteger();
        }
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!HttpMethod.POST.equals(request.getMethod())
                || !this.paths.contains(request.getPath().pathWithinApplication().value())) {
            return chain.filter(exchange);
        }
        String key = clientKey(request);
        if (counter(this.attempts, key).incrementAndGet() > this.maxAttempts) {
            log.warn("POST {} : limite de {} tentatives par minute atteinte pour {}", this.path, this.maxAttempts, key);
            return tooMany(exchange);
        }
        if (counter(this.global, GLOBAL).incrementAndGet() > this.maxGlobalAttempts) {
            log.warn("POST {} : plafond global de {} tentatives par minute atteint (dernière : {})", this.path, this.maxGlobalAttempts, key);
            return tooMany(exchange);
        }
        return chain.filter(exchange);
    }

    private static Mono<Void> tooMany(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().set("Retry-After", "60");
        return exchange.getResponse().setComplete();
    }
}
