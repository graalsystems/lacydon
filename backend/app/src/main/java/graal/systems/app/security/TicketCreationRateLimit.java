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
 * RATE limit of the public route {@code POST /api/v1/tickets} (SEC-8, 2026-10-06). A ticket is
 * opened without an account (support request, subscription): each call writes a row and sends a
 * business notification (e-mail), and nothing bounded their number. Same mechanism as device
 * enrollment ({@link PublicPostRateLimit}: {@code X-Real-IP}, /64 in IPv6, global cap, 429).
 *
 * <p>{@code graal.security.ticket-creation.max-attempts-per-minute} (default 5) per address,
 * {@code graal.security.ticket-creation.max-attempts-per-minute-global} (default 50) in total, per replica.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TicketCreationRateLimit extends PublicPostRateLimit {

    public static final String PATH = "/api/v1/tickets";
    public static final int DEFAULT_MAX_ATTEMPTS_PER_MINUTE = 5;
    public static final int DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE = 50;

    @Autowired
    public TicketCreationRateLimit(
            @Value("${graal.security.ticket-creation.max-attempts-per-minute:" + DEFAULT_MAX_ATTEMPTS_PER_MINUTE + "}") int maxAttempts,
            @Value("${graal.security.ticket-creation.max-attempts-per-minute-global:" + DEFAULT_MAX_GLOBAL_ATTEMPTS_PER_MINUTE + "}") int maxGlobalAttempts) {
        super(PATH, maxAttempts, maxGlobalAttempts);
    }
}
