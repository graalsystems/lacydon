package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedConstants;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The <strong>system</strong> authentication: what the monolith presents to its own managers
 * when the call does not come from any HTTP request.
 *
 * <p>This is the {@code runAsSystem()} that the plan announces for S6 ({@code docs/relaunch-plan.md},
 * "in-process bridges"). The legacy code did not need it: the event watcher was a separate
 * application ({@code system/jobs/kubernetes-tasks}) that called the API back through Feign with a
 * real {@code client_credentials} token of the {@code admin} realm. In a monolith, the watcher runs in
 * the same process as {@code EventManager}: calling its own API back over HTTP to give itself a
 * token would be one more loop (see {@code graal.systems.app.bridge.TenantRegistryBridges} for
 * what the previous one cost).</p>
 *
 * <p>What {@code EventManager.createEventForObjectTypeAndId} requires, read from the code: an
 * {@link AuthenticationType#CLIENT} whose principal is a {@link Jwt} issued by the {@code admin}
 * realm ({@code iss} ending with {@code realms/admin}). The token built here is
 * <strong>never signed, never issued, never accepted</strong> by the HTTP security chain: it
 * only exists in the Reactor context of the call, and only the process's code can set it.</p>
 */
public final class SystemAuthentications {

    public static final String SUBJECT = "graal-api";
    public static final String DEFAULT_ISSUER_ORIGIN = "http://graal-api.internal";

    private SystemAuthentications() {
    }

    /**
     * @param tenantId     the tenant on whose behalf the call is made
     * @param issuerOrigin the Keycloak origin ({@code keycloak.issuers}, first entry); empty ⇒
     *                     {@link #DEFAULT_ISSUER_ORIGIN}. Only the {@code realms/admin} ending matters.
     */
    public static InternalAuthentication system(String tenantId, String issuerOrigin) {
        String origin = StringUtils.isBlank(issuerOrigin) ? DEFAULT_ISSUER_ORIGIN : issuerOrigin.split(",")[0].trim();
        origin = origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
        Instant now = Instant.now();
        Jwt jwt = Jwt.withTokenValue("graal-system")
                .header("alg", "none")
                .issuer(origin + "/" + SharedConstants.ADMIN_REALM_FULL)
                .subject(SUBJECT)
                .claim("azp", SUBJECT)
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofHours(1)))
                .build();
        return new InternalAuthentication(tenantId, AuthenticationType.CLIENT, null, jwt, List.of(), true, null);
    }

    /**
     * True for the authentication set by {@link #system}: a token of value {@code graal-system}, never signed,
     * which the HTTP security chain cannot produce (it only keeps verified JWTs).
     */
    public static boolean isSystem(Object authentication) {
        return authentication instanceof InternalAuthentication internal
                && internal.getPrincipal() instanceof Jwt jwt
                && "graal-system".equals(jwt.getTokenValue())
                && SUBJECT.equals(jwt.getSubject());
    }

    /** Runs {@code mono} under the tenant's system authentication. */
    public static <T> Mono<T> runAsSystem(Mono<T> mono, String tenantId, String issuerOrigin) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(system(tenantId, issuerOrigin)));
    }
}
