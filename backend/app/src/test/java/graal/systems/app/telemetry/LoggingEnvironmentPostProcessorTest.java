package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.boot.support.EnvironmentPostProcessorApplicationListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** GRAAL_LOG_FORMAT / GRAAL_LOG_LEVEL → logging.structured.format.console / logging.level.root. */
class LoggingEnvironmentPostProcessorTest {

    @Test
    @DisplayName("plain, vide ou blanc : rien n'est posé — la boucle locale garde le texte (une valeur vide n'est pas « pas de valeur »)")
    void plainOrEmptyLeavesBootAlone() {
        assertThat(LoggingEnvironmentPostProcessor.properties("plain", "")).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties("", null)).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties("  ", "  ")).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties(null, null)).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties(" PLAIN ", "")).isEmpty();
    }

    @Test
    @DisplayName("ecs, logstash, gelf (casse et blancs ignorés) → logging.structured.format.console")
    void structuredFormats() {
        assertThat(LoggingEnvironmentPostProcessor.properties("ecs", "")).containsExactly(Map.entry("logging.structured.format.console", "ecs"));
        assertThat(LoggingEnvironmentPostProcessor.properties(" Logstash ", "")).containsEntry("logging.structured.format.console", "logstash");
        assertThat(LoggingEnvironmentPostProcessor.properties("GELF", "")).containsEntry("logging.structured.format.console", "gelf");
    }

    @Test
    @DisplayName("niveau racine facultatif ; une valeur inconnue arrête le démarrage en nommant la variable")
    void levelAndUnknownValues() {
        assertThat(LoggingEnvironmentPostProcessor.properties("plain", "debug")).containsExactly(Map.entry("logging.level.root", "DEBUG"));
        assertThatThrownBy(() -> LoggingEnvironmentPostProcessor.properties("json", ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_LOG_FORMAT=json");
        assertThatThrownBy(() -> LoggingEnvironmentPostProcessor.properties("ecs", "bavard"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_LOG_LEVEL=bavard");
    }

    @Test
    @DisplayName("sur un environnement : la source passe devant application.yml ; vide = aucune source ajoutée")
    void postProcessesAnEnvironment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.yml",
                Map.of("graal.logging.format", "ecs", "graal.logging.level", "", "logging.level.root", "INFO")));
        new LoggingEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getProperty("logging.structured.format.console")).isEqualTo("ecs");
        assertThat(environment.getProperty("logging.level.root")).isEqualTo("INFO");

        StandardEnvironment empty = new StandardEnvironment();
        empty.getPropertySources().addLast(new MapPropertySource("application.yml", Map.of("graal.logging.format", "")));
        new LoggingEnvironmentPostProcessor().postProcessEnvironment(empty, new SpringApplication());
        assertThat(empty.getPropertySources().contains(LoggingEnvironmentPostProcessor.SOURCE)).isFalse();
    }

    @Test
    @DisplayName("enregistré dans spring.factories, et passé AVANT l'initialisation des journaux")
    void registeredAndRunBeforeLoggingIsInitialized() throws Exception {
        // Les noms seulement : certains post-processeurs de Boot exigent des arguments de constructeur.
        java.util.List<String> registered = new java.util.ArrayList<>();
        for (java.net.URL url : java.util.Collections.list(getClass().getClassLoader().getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION))) {
            java.util.Properties factories = new java.util.Properties();
            try (java.io.InputStream in = url.openStream()) {
                factories.load(in);
            }
            for (String name : factories.getProperty(EnvironmentPostProcessor.class.getName(), "").split(",")) {
                registered.add(name.trim());
            }
        }
        assertThat(registered).contains(LoggingEnvironmentPostProcessor.class.getName());
        // Les deux écoutent ApplicationEnvironmentPreparedEvent : l'ordre le plus petit passe d'abord.
        assertThat(EnvironmentPostProcessorApplicationListener.DEFAULT_ORDER).isLessThan(LoggingApplicationListener.DEFAULT_ORDER);
    }
}
