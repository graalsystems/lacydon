package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Le FORMAT des journaux de graal-api : {@code graal.logging.format} ← {@code GRAAL_LOG_FORMAT}, traduit en
 * {@code logging.structured.format.console} de Spring Boot ; et, facultatif, le niveau racine
 * ({@code graal.logging.level} ← {@code GRAAL_LOG_LEVEL}).
 *
 * <ul>
 *   <li>{@code plain} (défaut) : le texte de toujours, la boucle locale ne change pas ;</li>
 *   <li>{@code ecs}, {@code logstash}, {@code gelf} : une ligne JSON par événement, avec le MDC (traceId,
 *       spanId, et ce que pose {@link RequestContextWebFilter} : locataire, appelant, route).</li>
 * </ul>
 *
 * <h2>Pourquoi un post-processeur</h2>
 * <p>Comme {@link TelemetryEnvironmentPostProcessor} : une valeur vide n'est pas « pas de valeur » (règle 7
 * de {@code backend/CLAUDE.md}). {@code logging.structured.format.console: ${GRAAL_LOG_FORMAT:}} posé en
 * YAML donnerait à Boot un format VIDE dès que la variable existe sans valeur, et {@code plain} n'est pas
 * un format que Boot connaisse. Ici, vide ou {@code plain} = la propriété de Boot n'est pas posée du tout ;
 * une valeur inconnue arrête le démarrage en la nommant, plutôt que de laisser Boot échouer sur un message
 * qui ne cite pas la variable.</p>
 *
 * <h2>Pourquoi ça arrive à temps</h2>
 * <p>Le format est lu par le {@code LoggingApplicationListener} (ordre {@code HIGHEST_PRECEDENCE + 20}) sur
 * l'{@code ApplicationEnvironmentPreparedEvent}. Les post-processeurs d'environnement passent sur le même
 * événement, dans l'{@code EnvironmentPostProcessorApplicationListener} ({@code HIGHEST_PRECEDENCE + 10}) :
 * avant lui. Ordre vérifié au {@code javap} sur spring-boot 4.1.1 le 2026-10-19 ; enregistré dans
 * {@code META-INF/spring.factories}, comme le post-processeur de télémétrie.</p>
 */
public class LoggingEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String FORMAT = "graal.logging.format";
    static final String LEVEL = "graal.logging.level";
    static final String SOURCE = "graal-logging";

    static final String PLAIN = "plain";
    /** Les formats structurés que Spring Boot 4.1 sait écrire (StructuredLogFormatterFactory). */
    static final List<String> STRUCTURED = List.of("ecs", "logstash", "gelf");
    static final List<String> LEVELS = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> properties = properties(environment.getProperty(FORMAT, ""), environment.getProperty(LEVEL, ""));
        if (!properties.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(SOURCE, properties));
        }
    }

    static Map<String, Object> properties(String format, String level) {
        Map<String, Object> properties = new HashMap<>();
        String f = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if (!f.isEmpty() && !PLAIN.equals(f)) {
            if (!STRUCTURED.contains(f)) {
                throw new IllegalArgumentException("GRAAL_LOG_FORMAT=" + format.trim() + " : format de journal inconnu (attendu : "
                        + PLAIN + ", " + String.join(", ", STRUCTURED) + ")");
            }
            properties.put("logging.structured.format.console", f);
        }
        String l = level == null ? "" : level.trim().toUpperCase(Locale.ROOT);
        if (!l.isEmpty()) {
            if (!LEVELS.contains(l)) {
                throw new IllegalArgumentException("GRAAL_LOG_LEVEL=" + level.trim() + " : niveau inconnu (attendu : "
                        + String.join(", ", LEVELS) + ")");
            }
            properties.put("logging.level.root", l);
        }
        return properties;
    }

    /** Après le chargement des fichiers de configuration (ConfigDataEnvironmentPostProcessor). */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
