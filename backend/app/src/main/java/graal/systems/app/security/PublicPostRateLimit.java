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
 * The RATE limit of a public {@code POST} route (without a token), shared since 2026-10-06 (SEC-8):
 * {@link DeviceRegistrationRateLimit} for {@code POST /api/v1/devices} (ADR 0027), and
 * {@link TicketCreationRateLimit} for {@code POST /api/v1/tickets}.
 *
 * <p>Fixed one-minute window, {@code maxAttempts} attempts per address, 429 with {@code Retry-After: 60}
 * beyond that. The address is <strong>{@code X-Real-IP}</strong>, which NGINX overwrites with the real address —
 * never {@code X-Forwarded-For[0]}, supplied by the caller (rule 10). Without {@code X-Real-IP}, a single bucket
 * "unidentified" (the {@code ForwardedHeaderTransformer} rewrites the connection address from
 * {@code X-Forwarded-For} before the filters: it is not reliable). An IPv6 is counted by its /64, a mapped
 * IPv4 as the IPv4. A global cap ({@code maxGlobalAttempts}) bounds a spread-out sweep; only the
 * attempts admitted by their bucket consume it. PER-REPLICA counters, accepted (audit R3.6).</p>
 */
@Slf4j
public abstract class PublicPostRateLimit implements WebFilter {

    private static final String GLOBAL = "*";
    static final String X_REAL_IP = "X-Real-IP";
    static final String UNIDENTIFIED = "unidentified";

    private final java.util.Set<String> paths;
    private final String path;
    private final int maxAttempts;
    private final int maxGlobalAttempts;
    private final Cache<String, AtomicInteger> attempts;
    /** Separate: size-based eviction of the address cache must never reset the global one to zero. */
    private final Cache<String, AtomicInteger> global;

    protected PublicPostRateLimit(String path, int maxAttempts, int maxGlobalAttempts) {
        this(java.util.Set.of(path), maxAttempts, maxGlobalAttempts);
    }

    /**
     * Several routes, ONE single budget (shared counters): {@code POST /devices} and
     * {@code POST /edge/enroll} are two doors to the same action, enrollment (ADR 0085 §7).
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

    /** The address itself for an IPv4, its /64 for an IPv6; never a DNS resolution. */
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
            log.warn("POST {}: limit of {} attempts per minute reached for {}", this.path, this.maxAttempts, key);
            return tooMany(exchange);
        }
        if (counter(this.global, GLOBAL).incrementAndGet() > this.maxGlobalAttempts) {
            log.warn("POST {}: global cap of {} attempts per minute reached (last: {})", this.path, this.maxGlobalAttempts, key);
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
