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
 * Obtaining an access token through the {@code client_credentials} flow.
 *
 * <p>Replaces {@code org.springframework.security.oauth:spring-security-oauth2}
 * ({@code ClientCredentialsResourceDetails} + {@code OAuth2RestTemplate}), a library end-of-life
 * since 2022 and incompatible with Spring Security 7. The modern equivalent of the only thing
 * the schedulers need — "give me a token for this id/secret pair at this
 * token endpoint" — is {@link RestClientClientCredentialsTokenResponseClient}.</p>
 *
 * <p>We do not go through {@code ClientRegistrationRepository} /
 * {@code OAuth2AuthorizedClientManager} as {@code BaseClientConfiguration} does on the side of the Feign
 * clients: here the credentials do not come from the configuration but from the tenant, at
 * runtime. A {@link ClientRegistration} is therefore built on the fly for each call, and
 * the token is not cached — exactly the behavior of the old
 * {@code OAuth2RestTemplate}, also created on each call.</p>
 *
 * <p>The client authentication method is {@link ClientAuthenticationMethod#CLIENT_SECRET_BASIC},
 * which matches the default of the old library ({@code AuthenticationScheme.header}).</p>
 */
public final class ClientCredentialsTokens {

    private static final RestClientClientCredentialsTokenResponseClient TOKEN_CLIENT =
            new RestClientClientCredentialsTokenResponseClient();

    private ClientCredentialsTokens() {
    }

    /**
     * @param registrationId registration identifier, purely technical: it is not sent
     *                       to the authorization server, it only serves to trace the call.
     * @param tokenUri       token endpoint (for example
     *                       {@code <authUrl>/realms/<realm>/protocol/openid-connect/token})
     * @return the access token value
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
