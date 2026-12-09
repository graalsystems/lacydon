package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Garde;
import graal.systems.app.GraalApplication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Le socle des tests qui demarrent le <strong>vrai</strong> {@code graal-api} : par son
 * {@code main} ({@code useMainMethod = ALWAYS}, donc avec le generateur de noms de beans de
 * {@link GraalApplication#application()}), avec {@code application.yml}, {@code graal-defaults.yml},
 * les drapeaux par defaut, les neuf migrations Liquibase, la chaine de securite unique et un vrai
 * serveur Netty sur un port libre.
 *
 * <p>Tous les tests qui heritent d'ici partagent LE MEME contexte (cache du TestContext de Spring :
 * memes annotations, memes proprietes) : il ne demarre qu'une fois par JVM de test.</p>
 */
@SpringBootTest(classes = GraalApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@AutoConfigureWebTestClient(timeout = "PT30S")
@Garde
public abstract class FullContextTest {

    @DynamicPropertySource
    static void fullContextProperties(DynamicPropertyRegistry registry) {
        FullContext.register(registry);
    }

    @Autowired
    protected WebTestClient client;

    @Autowired
    protected ConfigurableApplicationContext context;
}
