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
 * Les beans que les neuf anciens services declaraient chacun de leur cote, reunis ici une bonne
 * fois — etape 3 de l'ordre anti-casse de {@code docs/plan-relance.md}.
 *
 * <h2>Pourquoi c'est bloquant et pas cosmetique</h2>
 * <p>Deux definitions de bean portant le MEME nom dans un meme contexte ne se fusionnent pas :
 * depuis Boot 2.1, {@code spring.main.allow-bean-definition-overriding} est a {@code false} et le
 * demarrage echoue sur {@code BeanDefinitionOverrideException}. Mis a {@code true}, c'est pire :
 * la derniere definition lue gagne <strong>en silence</strong>. Compte mesure sur l'arbre du S2 :
 * {@code instantFactory} x9, {@code forwardedHeaderTransformer} x8, {@code codecCustomizer} x8,
 * {@code apiRouterFunction} x8.</p>
 *
 * <h2>Deux traitements, pas un</h2>
 * <ul>
 *   <li><strong>Beans identiques</strong> ({@code instantFactory}, {@code forwardedHeaderTransformer},
 *       {@code codecCustomizer}) : une seule definition, ici. Les copies des modules restent en
 *       place mais passent {@code @ConditionalOnMissingBean}, pour que chaque module reste montable
 *       seul par ses propres tests. Le determinisme tient a une chose : {@code CoreBeans} est le
 *       PREMIER {@code @Import} de {@link GraalApplication}, donc ses definitions sont enregistrees
 *       avant que la condition des modules ne soit evaluee.</li>
 *   <li><strong>Beans differents portant le meme nom</strong> ({@code apiRouterFunction}) :
 *       surtout pas de fusion. Chaque module garde SON routeur, renomme
 *       {@code <service>ApiRouterFunction}. WebFlux compose tous les beans {@code RouterFunction}
 *       du contexte ; il suffit que les noms different. C'est le « noms par contexte » de
 *       {@code .claude/agents/java-merge.md}.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CoreBeans {

    /**
     * Horloge injectable. Neuf {@code DomainConfiguration} la declaraient a l'identique
     * ({@code new DefaultInstantFactory()}), sans aucun ecart de comportement.
     */
    @Bean
    public InstantFactory instantFactory() {
        return new DefaultInstantFactory();
    }

    /** Les identifiants dérivés des endpoints de serving (F7.4, ADR 0063), de la même racine que le coffre. */
    @Bean
    public graal.systems.core.EndpointKeys endpointKeys(@Value("${graal.secrets.salt-key:}") String secret) {
        return new graal.systems.core.EndpointKeys(secret);
    }

    /** La clé des espaces de travail (ADR 0028) : cookie de session signé, identifiant dérivé de l'outil. */
    @Bean
    public WorkspaceKeys workspaceKeys(@Value("${platform.workspace.proxy-cookie-secret:}") String secret) {
        return new WorkspaceKeys(secret);
    }

    /**
     * Prise en compte des en-tetes {@code Forwarded} / {@code X-Forwarded-*}. WebFlux va chercher
     * ce bean <strong>par son nom</strong> ({@code WebHttpHandlerBuilder.FORWARDED_HEADER_TRANSFORMER_BEAN_NAME}) :
     * il ne faut surtout pas le renommer par service, contrairement au routeur.
     */
    @Bean
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    /**
     * Client d'administration Keycloak. {@code iam/extensions/keycloak-adapter} et
     * {@code tenant/extensions/keycloak-identity-adapter} le declaraient a l'identique (meme
     * constructeur, memes proprietes, meme {@code ResteasyClient}) : un seul suffit, et deux
     * feraient deux pools de connexions vers le meme Keycloak.
     */
    /*
     * S3+ : `keycloak.backchannel-endpoint`, PAS `keycloak.auth-endpoint`. Le provisionnement
     * des realms est un appel de serveur a serveur ; l'URL publique n'y servait qu'a faire
     * sortir le pod par l'ingress pour revenir sur le service d'a cote. Vide cote chart, la
     * propriete retombe sur l'URL publique : comportement inchange par defaut.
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
     * Client REST du client d'administration Keycloak.
     *
     * <p>Verification TLS ACTIVE (truststore de la JVM) depuis le 2026-10-05 : le
     * {@code disableTrustManager()} herite des deux modules d'origine est retire. Le backchannel
     * est en HTTP interne sur dev et prod, l'URL publique porte un certificat Let's Encrypt ; un
     * Keycloak a certificat prive se declare par le truststore de la JVM, jamais en coupant la
     * verification. {@code NoInsecureTlsTest} le garde.</p>
     */
    @Bean
    public ResteasyClient resteasyClient() {
        return ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .connectionPoolSize(20)
                .build();
    }

    /**
     * Plafond de taille des en-tetes de parties multipart, identique dans les huit modules REST.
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
