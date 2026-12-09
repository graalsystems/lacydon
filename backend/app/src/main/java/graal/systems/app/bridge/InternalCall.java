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
 * L'identite sous laquelle un pont appelle le domaine voisin : <strong>celle que l'appel HTTP
 * presentait</strong>, ni plus ni moins.
 *
 * <h2>Ce que l'appel HTTP faisait, lu dans le code</h2>
 * <p>Les adaptateurs {@code remote-*} appelaient {@code graal-api} lui-meme par Feign. Chaque appel
 * portait deux choses, et deux seulement :</p>
 * <ul>
 *   <li>l'en-tete {@code X-Tenant} = l'identifiant du locataire que l'appelant avait deja resolu ;</li>
 *   <li>un jeton {@code client_credentials} du client {@code internal.client-id}
 *       ({@code graal-internal} en dev, {@code dev/keycloak/README.md} §3), emis par le realm
 *       plateforme {@code admin} et portant le role realm {@code platform-admin}.</li>
 * </ul>
 * <p>La chaine de securite ({@code TenantBasedReactiveAuthenticationManagerResolver}) en faisait un
 * {@link InternalAuthentication} de type {@link AuthenticationType#CLIENT}, sans utilisateur, avec
 * {@code isAdmin = false} : c'est la ligne {@code new InternalAuthentication(tenantId,
 * authenticationType, null, jwt, null, false, null)} de ce resolveur. Tout ce que les gestionnaires
 * cibles decident ensuite, ils le decident sur cette authentification-la :</p>
 * <ul>
 *   <li>{@code AbstractRbacService.hasPermission} : accorde, par la branche « jeton machine du realm
 *       plateforme portant le role exige » ({@code isInternalPlatformToken}) ;</li>
 *   <li>les {@code isAdmin()} locaux des gestionnaires et des handlers (emetteur qui finit par
 *       {@code realms/admin}) : vrai — c'est ce qui ouvre {@code MessageManager.sendMessage},
 *       {@code SubscriptionManager.createSubscription} et la vue {@code Internal} des identites ;</li>
 *   <li>tout test sur {@code InternalAuthentication.isAdmin()} : faux, comme pour le vrai jeton.</li>
 * </ul>
 *
 * <h2>Ce que fait cette classe</h2>
 * <p>Elle reconstruit exactement cette authentification — meme type, meme emetteur (a l'origine
 * pres, dont seul le suffixe {@code realms/admin} est jamais lu), meme {@code azp}, meme role realm
 * — et la pose dans le contexte Reactor de l'appel au port cible, a la place de celle de
 * l'appelant, comme le faisait la frontiere HTTP. Un pont ne voit donc ni plus ni moins de droits
 * que l'appel qu'il remplace : il ne contourne aucun controle, et il n'en ajoute pas (executer la
 * cible sous l'utilisateur appelant ferait echouer, par exemple, l'inscription publique de
 * {@code POST /tickets}, qui n'a pas d'utilisateur, ou l'envoi d'un courriel de facturation).</p>
 *
 * <p>Le jeton construit ici n'est <strong>jamais signe, jamais emis, jamais accepte</strong> par la
 * chaine de securite HTTP : il n'existe que dans le contexte Reactor de l'appel, et seul le code du
 * processus peut l'y poser. Meme construction que {@code SystemAuthentications} du watcher de
 * runs, a une difference pres, voulue : ici {@code isAdmin} reste {@code false}, parce que c'etait
 * la valeur que l'appel HTTP produisait.</p>
 */
@Component
public class InternalCall {

    /** Origine par defaut de l'emetteur quand {@code keycloak.issuers} est vide. */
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

    /** L'authentification que l'appel HTTP interne produisait pour le locataire {@code tenantId}. */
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

    /** Execute {@code mono} sous l'identite de l'appel interne, pour le locataire {@code tenantId}. */
    public <T> Mono<T> as(String tenantId, Mono<T> mono) {
        return Mono.defer(() -> mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication(tenantId))));
    }

    /** Execute {@code flux} sous l'identite de l'appel interne, pour le locataire {@code tenantId}. */
    public <T> Flux<T> as(String tenantId, Flux<T> flux) {
        return Flux.defer(() -> flux.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication(tenantId))));
    }
}
