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
 * Limite de DÉBIT de la route publique {@code POST /api/v1/tickets} (SEC-8, 2026-10-06). L'ouverture d'un
 * ticket se fait sans compte (demande de support, souscription) : chaque appel écrit une ligne et envoie une
 * notification métier (courriel), et rien ne bornait leur nombre. Même mécanisme que l'enrôlement des
 * devices ({@link PublicPostRateLimit} : {@code X-Real-IP}, /64 en IPv6, plafond global, 429).
 *
 * <p>{@code graal.security.ticket-creation.max-attempts-per-minute} (défaut 5) par adresse,
 * {@code graal.security.ticket-creation.max-attempts-per-minute-global} (défaut 50) en tout, par réplique.</p>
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
