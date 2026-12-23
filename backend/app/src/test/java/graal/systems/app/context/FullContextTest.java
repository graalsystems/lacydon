package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
import graal.systems.app.GraalApplication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * The foundation of the tests that start the <strong>real</strong> {@code graal-api}: through its
 * {@code main} ({@code useMainMethod = ALWAYS}, hence with the bean name generator of
 * {@link GraalApplication#application()}), with {@code application.yml}, {@code graal-defaults.yml},
 * the default flags, the nine Liquibase migrations, the single security chain and a real
 * Netty server on a free port.
 *
 * <p>All tests that inherit from here share THE SAME context (Spring TestContext cache:
 * same annotations, same properties): it only starts once per test JVM.</p>
 */
@SpringBootTest(classes = GraalApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@AutoConfigureWebTestClient(timeout = "PT30S")
@Guard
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
