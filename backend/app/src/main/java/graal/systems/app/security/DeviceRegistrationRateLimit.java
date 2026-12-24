package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * RATE limit of the public route {@code POST /api/v1/devices} (ADR 0027 M7, security review of
 * 2026-10-01 point 4; debt 32 of {@code backend/CLAUDE.md}). Each attempt costs a PKCS#12
 * read and database queries; without a token, nothing else bounds it.
 *
 * <p>Fixed one-minute window, {@code graal.security.device-registration.max-attempts-per-minute}
 * attempts per address (default 10), 429 beyond that. The address is <strong>{@code X-Real-IP}</strong>,
 * which NGINX overwrites with the real address — never {@code X-Forwarded-For[0]}, supplied by the caller
 * (rule 10). Without {@code X-Real-IP} (direct access, development workstation), NOT the connection
 * address: the {@code ForwardedHeaderTransformer} rewrites it from {@code X-Forwarded-For} BEFORE
 * the filters (and removes the header), so a caller could change bucket on every
 * request. All these requests share a single bucket, "unidentified".</p>
 *
 * <h2>PER-REPLICA counters, and that is accepted (audit R3.6)</h2>
 * <p>The counters are in memory, local to the pod. With N replicas behind the Service, an address
 * therefore gets up to N × {@code max-attempts-per-minute} attempts per minute (20 with two
 * replicas, at the default). This is not the access control — the enrollment signature, and
 * single use through {@code delete … returning}, in the database, are: the limit only bounds the
 * COST (PKCS#12 read, queries) of a sweep. Doubling that cost remains bounded, and moving it to the database
 * would add a write per attempt on the public route — exactly what it protects. Whoever
 * wants the exact bound divides the value by the number of replicas.</p>
 *
 * <h2>IPv6 per /64, and a global cap (debt 40, point 4, 2026-10-02)</h2>
 * <p>An IPv6 is counted by its <strong>/64</strong> prefix: a subscriber receives at least one, and
 * changing address within one's /64 no longer changes bucket. A mapped IPv4 ({@code ::ffff:a.b.c.d})
 * counts as the IPv4. An unreadable value falls into the "unidentified" bucket.</p>
 * <p>On top of that, a <strong>global cap</strong>
 * ({@code graal.security.device-registration.max-attempts-per-minute-global}, default 100) bounds a
 * sweep spread over many addresses. Only the attempts admitted by their bucket
 * consume it: a single address never exhausts more than its share, the cap does not become a
 * single-source denial of service.</p>
 *
 * <p>The mechanism has been common to the public routes since 2026-10-06: {@link PublicPostRateLimit}.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeviceRegistrationRateLimit extends PublicPostRateLimit {

    public static final int DEFAULT_MAX_ATTEMPTS_PER_MINUTE = 10;
    public static final int DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE = 100;

    DeviceRegistrationRateLimit(int maxAttempts) {
        this(maxAttempts, DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE);
    }

    @Autowired
    public DeviceRegistrationRateLimit(
            @Value("${graal.security.device-registration.max-attempts-per-minute:" + DEFAULT_MAX_ATTEMPTS_PER_MINUTE + "}") int maxAttempts,
            @Value("${graal.security.device-registration.max-attempts-per-minute-global:" + DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE + "}") int maxGlobalAttempts) {
        // ADR 0085 §7: POST /api/v1/edge/enroll shares the budget of POST /api/v1/devices.
        super(DeviceRegistrationBodyLimit.PATHS, maxAttempts, maxGlobalAttempts);
    }
}
