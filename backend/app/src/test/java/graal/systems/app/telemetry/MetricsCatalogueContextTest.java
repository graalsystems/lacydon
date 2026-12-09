package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContextTest;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le catalogue des métriques Prometheus {@code graal_*} de {@code graal-api}, comparé à
 * {@code deploy/graal/observability/metrics.txt} — la liste que lisent les tableaux de bord et les
 * alertes. Un nom renommé ou retiré casse ce test avant de casser une alerte en production.
 *
 * <ul>
 *   <li>La liste est RENDUE depuis {@link GraalMeter} par un registre Prometheus neuf (chaque compteur
 *       observé une fois) : les noms réels de l'exposition ({@code _total}, {@code _seconds_bucket}…),
 *       y compris ceux qu'aucune requête du test n'a encore fait apparaître ;</li>
 *   <li>{@code /actuator/prometheus} du VRAI contexte n'expose aucun nom {@code graal_*} hors de cette
 *       liste (pas de compteur construit à côté du catalogue).</li>
 * </ul>
 *
 * <p>Mettre à jour après un ajout VOULU : {@code INVENTORY_UPDATE=true ./mvnw -pl app test
 * -Dtest=MetricsCatalogueContextTest -Dsurefire.failIfNoSpecifiedTests=false}, puis relire le diff.
 * La CI lit ce fichier dans un clone partiel : il est dans {@code sparseCheckoutDirectories} de
 * {@code .operateur/ci/pipelines/graal-jvm-application-pipeline.yaml}.</p>
 */
class MetricsCatalogueContextTest extends FullContextTest {

    /** Répertoire de travail de surefire : backend/app. */
    static final Path REFERENCE = Path.of("..", "..", "deploy", "graal", "observability", "metrics.txt");
    private static final boolean UPDATE = Boolean.getBoolean("inventory.update")
            || Boolean.parseBoolean(System.getenv("INVENTORY_UPDATE"));

    private static final String HEADER = """
            # Métriques Prometheus graal_* exposées par graal-api sur /actuator/prometheus (VMPodScrape du chart).
            # Rendu depuis le catalogue GraalMeter (backend/app/.../core/metrics/GraalMeter.java) par
            # MetricsCatalogueContextTest ; régénérer par INVENTORY_UPDATE=true, ne jamais éditer à la main.
            # Tags : aucun locataire, projet, job, run ni utilisateur (MeterTagsContextTest).
            """;

    /** Les noms de séries Prometheus du catalogue, triés. */
    static List<String> rendered() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        for (GraalMeter meter : GraalMeter.values()) {
            String[] values = meter.tagKeys().stream().map(k -> "x").toArray(String[]::new);
            switch (meter.kind()) {
                case COUNTER -> meter.counter(registry, values).increment();
                case TIMER -> meter.timer(registry, values).record(java.time.Duration.ofSeconds(1));
                case GAUGE -> meter.gauge(registry, new AtomicInteger(1), AtomicInteger::get, values);
            }
        }
        return names(registry.scrape());
    }

    /** Les noms de séries {@code graal_*} d'une exposition Prometheus (texte), triés et uniques. */
    static List<String> names(String exposition) {
        Set<String> names = new TreeSet<>();
        for (String line : exposition.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int end = line.indexOf('{');
            if (end < 0) {
                end = line.indexOf(' ');
            }
            String name = end < 0 ? line : line.substring(0, end);
            if (name.startsWith("graal_")) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    @Test
    @DisplayName("deploy/graal/observability/metrics.txt est le rendu du catalogue GraalMeter")
    void theReferenceIsTheRenderedCatalogue() throws IOException {
        List<String> rendered = rendered();
        assertThat(rendered).as("catalogue rendu").isNotEmpty().allMatch(n -> n.startsWith("graal_"));
        if (UPDATE) {
            Files.createDirectories(REFERENCE.getParent());
            Files.writeString(REFERENCE, HEADER + String.join("\n", rendered) + "\n", StandardCharsets.UTF_8);
            return;
        }
        assertThat(REFERENCE).as("référence (INVENTORY_UPDATE=true pour la créer)").exists();
        List<String> expected = Files.readAllLines(REFERENCE, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .toList();
        assertThat(rendered).as("catalogue rendu contre %s (INVENTORY_UPDATE=true après un changement voulu, puis relire le diff)", REFERENCE)
                .containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("/actuator/prometheus du vrai contexte n'expose aucun graal_* hors du catalogue")
    void theApplicationExposesOnlyCataloguedNames() {
        // Une requête servie : http.server.requests existe, avec ses seuils SLO (application.yml).
        this.client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();
        // L'exposition complète dépasse les 256 Kio par défaut du client une fois la suite passée (une série
        // de buckets par route servie) : tampon élargi pour CE test.
        EntityExchangeResult<String> scrape = this.client.mutate()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build()
                .get().uri("/actuator/prometheus").exchange()
                .expectBody(String.class).returnResult();
        assertThat(scrape.getStatus().value()).as(scrape.getResponseBody()).isEqualTo(200);
        List<String> exposed = names(scrape.getResponseBody());
        assertThat(exposed).as("graal_* exposés au démarrage (jauge du leader, audit, relevés d'usage)")
                .contains("graal_cluster_leader", "graal_run_watcher_watches", "graal_audit_actions_total", "graal_metrics_samples_total");
        assertThat(rendered()).as("catalogue").containsAll(exposed);
        // Les tableaux de bord (p95 par route) lisent ces buckets : 8 seuils fixes, de 50 ms à 10 s.
        assertThat(scrape.getResponseBody()).as("buckets SLO des requêtes HTTP servies")
                .contains("http_server_requests_seconds_bucket{")
                .contains("le=\"0.05\"").contains("le=\"0.25\"").contains("le=\"2.5\"").contains("le=\"10.0\"");
        assertThat(Arrays.stream(GraalMeter.values()).map(GraalMeter::meterName)).allMatch(n -> n.startsWith("graal."));
    }
}
