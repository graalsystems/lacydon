package graal.systems.app.bridge;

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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The identity under which a bridge calls the neighboring domain: <strong>the one that the HTTP call
 * presented</strong>, no more, no less.
 *
 * <h2>What the HTTP call did, as read in the code</h2>
 * <p>The {@code remote-*} adapters called {@code graal-api} itself through Feign. Each call
 * carried two things, and two only:</p>
 * <ul>
 *   <li>the {@code X-Tenant} header = the identifier of the tenant that the caller had already resolved;</li>
 *   <li>a {@code client_credentials} token of the {@code internal.client-id} client
 *       ({@code graal-internal} in dev, {@code dev/keycloak/README.md} §3), issued by the platform
 *       realm {@code admin} and carrying the realm role {@code platform-admin}.</li>
 * </ul>
 * <p>The security chain ({@code TenantBasedReactiveAuthenticationManagerResolver}) turned it into an
 * {@link InternalAuthentication} of type {@link AuthenticationType#CLIENT}, without a user, with
 * {@code isAdmin = false}: that is the line {@code new InternalAuthentication(tenantId,
 * authenticationType, null, jwt, null, false, null)} of that resolver. Everything the target
 * managers then decide, they decide on that authentication:</p>
 * <ul>
 *   <li>{@code AbstractRbacService.hasPermission}: grants, through the branch "machine token of the platform
 *       realm carrying the required role" ({@code isInternalPlatformToken});</li>
 *   <li>the local {@code isAdmin()} of the managers and handlers (issuer ending in
 *       {@code realms/admin}): true — this is what opens {@code MessageManager.sendMessage},
 *       {@code SubscriptionManager.createSubscription} and the {@code Internal} view of identities;</li>
 *   <li>any test on {@code InternalAuthentication.isAdmin()}: false, as for the real token.</li>
 * </ul>
 *
 * <h2>What this class does</h2>
 * <p>It rebuilds exactly that authentication — same type, same issuer (except for the
 * origin, of which only the {@code realms/admin} suffix is ever read), same {@code azp}, same realm role
 * — and puts it into the Reactor context of the call to the target port, in place of the
 * caller's, as the HTTP boundary did. A bridge therefore sees neither more nor fewer permissions
 * than the call it replaces: it bypasses no check, and it adds none (executing the
 * target under the calling user would, for example, make public sign-up through
 * {@code POST /tickets} fail, since it has no user, or the sending of a billing e-mail).</p>
 *
 * <p>The token built here is <strong>never signed, never issued, never accepted</strong> by the
 * HTTP security chain: it only exists in the Reactor context of the call, and only the code of the
 * process can put it there. Same construction as the {@code SystemAuthentications} of the run
 * watcher, with one intentional difference: here {@code isAdmin} stays {@code false}, because that was
 * the value the HTTP call produced.</p>
 */
@Component
public class InternalCall {

    /** Default origin of the issuer when {@code keycloak.issuers} is empty. */
    static final String DEFAULT_ISSUER_ORIGIN = "http://graal-api.internal";

    private final String issuerOrigin;
    private final String clientId;
    private final String platformRole;

    public InternalCall(
            @Value("${keycloak.issuers:}") String issuers,
            @Value("${internal.client-id:graal-api}") String clientId,
            @Value("${graal.security.rbac.admin-realm-role:platform-admin}") String platformRole) {
        String origin = StringUtils.isBlank(issuers) ? DEFAULT_ISSUER_ORIGIN : issuers.split(",")[0].trim();
        this.issuerOrigin = StringUtils.removeEnd(origin, "/");
        this.clientId = StringUtils.defaultIfBlank(clientId, "graal-api");
        this.platformRole = platformRole;
    }

    /** The authentication that the internal HTTP call produced for tenant {@code tenantId}. */
    public InternalAuthentication authentication(String tenantId) {
        Instant now = Instant.now();
        Jwt.Builder jwt = Jwt.withTokenValue("graal-internal-call")
                .header("alg", "none")
                .issuer(this.issuerOrigin + "/" + SharedConstants.ADMIN_REALM_FULL)
                .subject(this.clientId)
                .claim("azp", this.clientId)
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(5)));
        if (StringUtils.isNotBlank(this.platformRole)) {
            jwt.claim("realm_access", Map.of("roles", List.of(this.platformRole)));
        }
        return new InternalAuthentication(tenantId, AuthenticationType.CLIENT, null, jwt.build(), null, false, null);
    }

    /** Executes {@code mono} under the identity of the internal call, for tenant {@code tenantId}. */
    public <T> Mono<T> as(String tenantId, Mono<T> mono) {
        return Mono.defer(() -> mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication(tenantId))));
    }

    /** Executes {@code flux} under the identity of the internal call, for tenant {@code tenantId}. */
    public <T> Flux<T> as(String tenantId, Flux<T> flux) {
        return Flux.defer(() -> flux.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication(tenantId))));
    }
}
