package graal.systems.app;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceKeys;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.core.date.InstantFactory;
import jakarta.ws.rs.client.ClientBuilder;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.HttpMessageReader;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;

/**
 * The beans that the nine former services each declared on their own side, gathered here once and for
 * all — step 3 of the anti-breakage order of {@code docs/relaunch-plan.md}.
 *
 * <h2>Why it is blocking and not cosmetic</h2>
 * <p>Two bean definitions carrying the SAME name in the same context do not merge:
 * since Boot 2.1, {@code spring.main.allow-bean-definition-overriding} is {@code false} and
 * startup fails on {@code BeanDefinitionOverrideException}. Set to {@code true}, it is worse:
 * the last definition read wins <strong>silently</strong>. Count measured on the S2 tree:
 * {@code instantFactory} x9, {@code forwardedHeaderTransformer} x8, {@code codecCustomizer} x8,
 * {@code apiRouterFunction} x8.</p>
 *
 * <h2>Two treatments, not one</h2>
 * <ul>
 *   <li><strong>Identical beans</strong> ({@code instantFactory}, {@code forwardedHeaderTransformer},
 *       {@code codecCustomizer}): a single definition, here. The modules' copies stay in
 *       place but become {@code @ConditionalOnMissingBean}, so that each module remains mountable
 *       on its own by its own tests. Determinism depends on one thing: {@code CoreBeans} is the
 *       FIRST {@code @Import} of {@link GraalApplication}, so its definitions are registered
 *       before the modules' condition is evaluated.</li>
 *   <li><strong>Different beans carrying the same name</strong> ({@code apiRouterFunction}):
 *       above all no merge. Each module keeps ITS router, renamed
 *       {@code <service>ApiRouterFunction}. WebFlux composes all the {@code RouterFunction} beans
 *       of the context; it is enough for the names to differ. This is the "names per context" of
 *       {@code .claude/agents/java-merge.md}.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CoreBeans {

    /**
     * Injectable clock. Nine {@code DomainConfiguration} declared it identically
     * ({@code new DefaultInstantFactory()}), without any difference in behavior.
     */
    @Bean
    public InstantFactory instantFactory() {
        return new DefaultInstantFactory();
    }

    /** The derived identifiers of the serving endpoints (F7.4, ADR 0063), from the same root as the vault. */
    @Bean
    public graal.systems.core.EndpointKeys endpointKeys(@Value("${graal.secrets.salt-key:}") String secret,
                                                        @Value("${graal.secrets.previous-salt-keys:}") String previousSecrets) {
        return new graal.systems.core.EndpointKeys(secret, graal.systems.vault.VaultConfiguration.previousRoots(previousSecrets));
    }

    /** The key of the workspaces (ADR 0028): signed session cookie, derived identifier of the tool. */
    @Bean
    public WorkspaceKeys workspaceKeys(@Value("${platform.workspace.proxy-cookie-secret:}") String secret) {
        return new WorkspaceKeys(secret);
    }

    /**
     * Handling of the {@code Forwarded} / {@code X-Forwarded-*} headers. WebFlux looks up
     * this bean <strong>by its name</strong> ({@code WebHttpHandlerBuilder.FORWARDED_HEADER_TRANSFORMER_BEAN_NAME}):
     * it must absolutely not be renamed per service, unlike the router.
     */
    @Bean
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    /**
     * Keycloak administration client. {@code iam/extensions/keycloak-adapter} and
     * {@code tenant/extensions/keycloak-identity-adapter} declared it identically (same
     * constructor, same properties, same {@code ResteasyClient}): one is enough, and two
     * would make two connection pools to the same Keycloak.
     */
    /*
     * S3+: `keycloak.backchannel-endpoint`, NOT `keycloak.auth-endpoint`. Realm
     * provisioning is a server-to-server call; the public URL only served to make the pod
     * go out through the ingress to come back to the service next door. Left empty on the chart side, the
     * property falls back to the public URL: behavior unchanged by default.
     */
    @Bean
    public Keycloak keycloakAdminClient(
            @Value("${keycloak.backchannel-endpoint}") String authUrl,
            @Value("${keycloak.admin.realm}") String masterRealm,
            @Value("${keycloak.admin.username}") String username,
            @Value("${keycloak.admin.password}") String password,
            @Value("${keycloak.admin.client-id}") String adminClientId,
            ResteasyClient resteasyClient) {
        return KeycloakBuilder.builder()
                .serverUrl(authUrl)
                .realm(masterRealm)
                .username(username)
                .password(password)
                .clientId(adminClientId)
                .resteasyClient(resteasyClient)
                .build();
    }

    /**
     * REST client of the Keycloak administration client.
     *
     * <p>TLS verification ACTIVE (JVM truststore) since 2026-10-05: the
     * {@code disableTrustManager()} inherited from the two original modules is removed. The backchannel
     * is internal HTTP on dev and prod, the public URL carries a Let's Encrypt certificate; a
     * Keycloak with a private certificate is declared through the JVM truststore, never by switching off
     * verification. {@code NoInsecureTlsTest} guards it.</p>
     */
    @Bean
    public ResteasyClient resteasyClient() {
        return ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .connectionPoolSize(20)
                .build();
    }

    /**
     * Size cap of multipart part headers, identical in the eight REST modules.
     */
    @Bean
    public CodecCustomizer codecCustomizer() {
        return codecs -> codecs.defaultCodecs().configureDefaultCodec(codec -> {
            if (codec instanceof MultipartHttpMessageReader multipart) {
                HttpMessageReader<Part> partReader = multipart.getPartReader();
                if (partReader instanceof DefaultPartHttpMessageReader defaultPartReader) {
                    defaultPartReader.setMaxHeadersSize(10 * 1024);
                }
            }
        });
    }
}
