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
 * L'authentification <strong>système</strong> : ce que le monolithe présente à ses propres managers
 * quand l'appel ne vient d'aucune requête HTTP.
 *
 * <p>C'est le {@code runAsSystem()} que le plan annonce pour le S6 ({@code docs/plan-relance.md},
 * « bridges in-process »). Le legacy n'en avait pas besoin : le watcher d'événements était une
 * application à part ({@code system/jobs/kubernetes-tasks}) qui rappelait l'API par Feign avec un
 * vrai jeton {@code client_credentials} du realm {@code admin}. En monolithe, le watcher tourne dans
 * le même processus que {@code EventManager} : rappeler sa propre API par HTTP pour se donner un
 * jeton serait une boucle de plus (voir {@code graal.systems.app.bridge.TenantRegistryBridges} pour
 * ce que la précédente a coûté).</p>
 *
 * <p>Ce que {@code EventManager.createEventForObjectTypeAndId} exige, lu dans le code : un
 * {@link AuthenticationType#CLIENT} dont le principal est un {@link Jwt} émis par le realm
 * {@code admin} ({@code iss} finissant par {@code realms/admin}). Le jeton construit ici n'est
 * <strong>jamais signé, jamais émis, jamais accepté</strong> par la chaîne de sécurité HTTP : il
 * n'existe que dans le contexte Reactor de l'appel, et seul le code du processus peut le poser.</p>
 */
public final class SystemAuthentications {

    public static final String SUBJECT = "graal-api";
    public static final String DEFAULT_ISSUER_ORIGIN = "http://graal-api.internal";

    private SystemAuthentications() {
    }

    /**
     * @param tenantId     le locataire au nom duquel l'appel est fait
     * @param issuerOrigin l'origine de Keycloak ({@code keycloak.issuers}, première entrée) ; vide ⇒
     *                     {@link #DEFAULT_ISSUER_ORIGIN}. Seule la fin {@code realms/admin} compte.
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
     * Vrai pour l'authentification posée par {@link #system} : un jeton de valeur {@code graal-system}, jamais signé,
     * que la chaîne de sécurité HTTP ne peut pas produire (elle ne garde que des JWT vérifiés).
     */
    public static boolean isSystem(Object authentication) {
        return authentication instanceof InternalAuthentication internal
                && internal.getPrincipal() instanceof Jwt jwt
                && "graal-system".equals(jwt.getTokenValue())
                && SUBJECT.equals(jwt.getSubject());
    }

    /** Exécute {@code mono} sous l'authentification système du locataire. */
    public static <T> Mono<T> runAsSystem(Mono<T> mono, String tenantId, String issuerOrigin) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(system(tenantId, issuerOrigin)));
    }
}
