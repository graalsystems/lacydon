package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.security.oauth2.client.endpoint.OAuth2ClientCredentialsGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;

/**
 * Obtention d'un jeton d'accès par le flux {@code client_credentials}.
 *
 * <p>Remplace {@code org.springframework.security.oauth:spring-security-oauth2}
 * ({@code ClientCredentialsResourceDetails} + {@code OAuth2RestTemplate}), bibliothèque en fin de
 * vie depuis 2022 et incompatible avec Spring Security 7. L'équivalent moderne du seul geste dont
 * les ordonnanceurs ont besoin — « donne-moi un jeton pour ce couple identifiant/secret sur ce
 * point d'émission » — est {@link RestClientClientCredentialsTokenResponseClient}.</p>
 *
 * <p>On ne passe pas par {@code ClientRegistrationRepository} /
 * {@code OAuth2AuthorizedClientManager} comme le fait {@code BaseClientConfiguration} côté clients
 * Feign : ici les identifiants ne viennent pas de la configuration mais du locataire, à
 * l'exécution. Un {@link ClientRegistration} est donc construit à la volée pour chaque appel, et
 * le jeton n'est pas mis en cache — exactement le comportement de l'ancien
 * {@code OAuth2RestTemplate} créé lui aussi à chaque appel.</p>
 *
 * <p>Le mode d'authentification cliente est {@link ClientAuthenticationMethod#CLIENT_SECRET_BASIC},
 * qui correspond au défaut de l'ancienne bibliothèque ({@code AuthenticationScheme.header}).</p>
 */
public final class ClientCredentialsTokens {

    private static final RestClientClientCredentialsTokenResponseClient TOKEN_CLIENT =
            new RestClientClientCredentialsTokenResponseClient();

    private ClientCredentialsTokens() {
    }

    /**
     * @param registrationId identifiant d'enregistrement, purement technique : il n'est pas envoyé
     *                       au serveur d'autorisation, il ne sert qu'à tracer l'appel.
     * @param tokenUri       point d'émission des jetons (par exemple
     *                       {@code <authUrl>/realms/<realm>/protocol/openid-connect/token})
     * @return la valeur du jeton d'accès
     */
    public static String accessToken(String registrationId, String tokenUri, String clientId, String clientSecret) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(registrationId)
                .tokenUri(tokenUri)
                .clientId(clientId)
                .clientSecret(clientSecret)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .build();

        return TOKEN_CLIENT.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration))
                .getAccessToken()
                .getTokenValue();
    }
}
