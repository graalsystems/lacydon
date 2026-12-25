package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.net.InetAddresses;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Who is there (ADR 0139): the password of a Basic authentication, whose user name means nothing, or a bearer token.
 * Asked at every request; an accepted password is remembered a short while, under its digest, for this replica only.
 * Refused passwords are counted per address, per replica, like the other public doors.
 */
class SqlEndpointGate {

    private static final int MAX_PASSWORD = 4_096;

    static final class TooMany extends RuntimeException {
        TooMany() {
            super(null, null, false, false);
        }
    }

    private record Known(Caller caller, Instant until) {
    }

    private final SqlEndpointAuthenticator authenticator;
    private final Duration kept;
    private final int failuresPerMinute;
    private final InstantSource clock;
    private final Cache<String, Known> known = CacheBuilder.newBuilder().maximumSize(10_000)
            .expireAfterWrite(1, TimeUnit.MINUTES).build();
    private final Cache<String, AtomicInteger> failures = CacheBuilder.newBuilder().maximumSize(100_000)
            .expireAfterWrite(1, TimeUnit.MINUTES).build();

    SqlEndpointGate(SqlEndpointAuthenticator authenticator, SqlEndpointSettings settings, InstantSource clock) {
        this.authenticator = authenticator;
        this.kept = settings.authenticationCache();
        this.failuresPerMinute = settings.failedAttemptsPerMinute();
        this.clock = clock;
    }

    /** Empty: nobody. */
    Mono<Caller> authenticate(HttpHeaders headers) {
        return Mono.defer(() -> {
            String password = password(headers.getOrEmpty(HttpHeaders.AUTHORIZATION));
            if (password == null) {
                return Mono.empty();
            }
            String digest = digest(password);
            Known remembered = this.known.getIfPresent(digest);
            if (remembered != null && this.clock.instant().isBefore(remembered.until())) {
                return Mono.just(remembered.caller());
            }
            String address = address(headers);
            AtomicInteger refused = this.failures.getIfPresent(address);
            if (refused != null && refused.get() >= this.failuresPerMinute) {
                return Mono.error(new TooMany());
            }
            return this.authenticator.authenticate(password)
                    .doOnNext(caller -> {
                        Instant asked = this.clock.instant().plus(this.kept);
                        this.known.put(digest, new Known(caller, asked.isBefore(caller.until()) ? asked : caller.until()));
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        this.known.invalidate(digest);
                        this.failures.asMap().computeIfAbsent(address, a -> new AtomicInteger()).incrementAndGet();
                        return Mono.empty();
                    }));
        });
    }

    private static String password(List<String> authorization) {
        if (authorization.size() != 1) {
            return null;
        }
        String value = authorization.getFirst().strip();
        String password = null;
        if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            password = value.substring(7).strip();
        } else if (value.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(value.substring(6).strip()), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                password = colon < 0 ? null : decoded.substring(colon + 1);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return password == null || password.isEmpty() || password.length() > MAX_PASSWORD ? null : password;
    }

    /** {@code X-Real-IP}, which the ingress overwrites; an IPv6 by its /64. Without it, one bucket for everybody. */
    static String address(HttpHeaders headers) {
        String real = StringUtils.trimToEmpty(headers.getFirst("X-Real-IP"));
        if (!InetAddresses.isInetAddress(real)) {
            return "unidentified";
        }
        InetAddress parsed = InetAddresses.forString(real);
        if (!(parsed instanceof Inet6Address)) {
            return parsed.getHostAddress();
        }
        byte[] prefix = Arrays.copyOf(parsed.getAddress(), 16);
        Arrays.fill(prefix, 8, 16, (byte) 0);
        try {
            return InetAddress.getByAddress(prefix).getHostAddress() + "/64";
        } catch (UnknownHostException e) {
            return "unidentified";
        }
    }

    private static String digest(String password) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
