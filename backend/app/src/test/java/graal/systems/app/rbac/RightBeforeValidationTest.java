package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pas d'ORACLE D'EXISTENCE par la validation (2026-10-05). Une utilisatrice du locataire SANS affectation (carole)
 * rejoue chaque écriture du contrat avec un corps VIDE et un corps INVALIDE (JSON bien formé, types faux). Mesuré :
 * 34 opérations lui rendent 400 avant tout contrôle de droit. Ce 400 ne révèle que la FORME du contrat, qui est
 * public ({@code merged.yaml}) — sauf s'il distingue une ressource qui existe d'une qui n'existe pas. La règle
 * gardée est donc celle-ci : sur une route qui désigne une ressource, le statut de carole est le même pour un
 * identifiant existant et pour un identifiant inexistant, à moins qu'elle puisse de toute façon LIRE la ressource
 * ({@code GET} 2xx : le 400 ne lui apprend rien de plus). Mesuré le 2026-10-05 : aucun oracle (les cinq routes où
 * le statut diffère — PATCH de règle de pare-feu, ticket, moyen de paiement, facture, POST de version de runtime —
 * désignent des ressources qu'elle lit déjà). Les écarts voulus sont dans {@code rbac/droit-avant-validation.tsv},
 * liste qui ne peut que baisser.
 */
class RightBeforeValidationTest extends FullContextTest {

    static final String INVENTORY = "rbac/droit-avant-validation.tsv";
    static final String INVALID = "{\"name\":[\"x\"],\"description\":{\"a\":1},\"type\":[1],\"options\":\"pas un objet\",\"labels\":7}";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purge();
    }

    @Test
    @DisplayName("la validation ne distingue jamais, pour qui n'a pas le droit, une ressource existante d'une inexistante")
    void noValidationErrorBeforeTheRight() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (WritesRequireAPermissionTest.Operation op : WritesRequireAPermissionTest.writes()) {
            if (!op.hasBody() || op.contentType().startsWith("multipart/")) {
                continue;
            }
            for (String variant : new String[]{"vide", "invalide"}) {
                String body = "PATCH".equals(op.method())
                        ? ("vide".equals(variant) ? "[]" : "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":[1]}]")
                        : ("vide".equals(variant) ? "{}" : INVALID);
                EntityExchangeResult<String> r = this.client.method(HttpMethod.valueOf(op.method())).uri(WritesRequireAPermissionTest.concrete(op.path()))
                        .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                        .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                        .contentType(MediaType.parseMediaType(op.contentType())).bodyValue(body)
                        .exchange().expectBody(String.class).returnResult();
                int status = r.getStatus().value();
                report.add(op.key() + "\t" + variant + "\t" + status);
                if (status / 100 != 5 && op.path().contains("{")) {
                    // même appel sur des identifiants INEXISTANTS : un statut différent est un oracle d'existence
                    String unknown = op.path().replaceAll("\\{[^}]+}", "inexistant-" + java.util.UUID.randomUUID());
                    int other = this.client.method(HttpMethod.valueOf(op.method())).uri("/api/v1" + unknown)
                            .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                            .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                            .contentType(MediaType.parseMediaType(op.contentType())).bodyValue(body)
                            .exchange().expectBody(String.class).returnResult().getStatus().value();
                    report.add(op.key() + "\t" + variant + "-inexistant\t" + other);
                    if (other != status && (status == 400 || other == 400)) {
                        // la ressource est-elle de toute façon LISIBLE par carole ? alors le 400 ne révèle rien de plus
                        int read = this.client.get().uri(WritesRequireAPermissionTest.concrete(op.path()))
                                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                                .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                                .exchange().expectBody(String.class).returnResult().getStatus().value();
                        report.add(op.key() + "\tGET\t" + read);
                        if (read / 100 != 2) {
                            observed.merge(op.key(), variant, (a, b) -> a + "," + b);
                        }
                    }
                }
            }
        }
        Files.writeString(Path.of("target/droit-avant-validation.tsv"), String.join("\n", report) + "\n");

        Map<String, String> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INVENTORY)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    String[] f = line.split("\t");
                    expected.put(f[0], f[1]);
                }
            }
        }
        List<String> news = new ArrayList<>();
        observed.forEach((k, v) -> {
            if (!v.equals(expected.get(k))) {
                news.add(k + " → 400 (" + v + ")");
            }
        });
        List<String> gone = new ArrayList<>();
        expected.forEach((k, v) -> {
            if (!v.equals(observed.get(k))) {
                gone.add(k + " (attendu « " + v + " », observé « " + observed.getOrDefault(k, "jamais 400") + " »)");
            }
        });
        assertThat(report).as("appels").hasSizeGreaterThan(100);
        assertThat(news).as("oracles d'existence par la validation, absents de " + INVENTORY).isEmpty();
        assertThat(gone).as("lignes de " + INVENTORY + " qui ne se constatent plus : les retirer").isEmpty();
    }
}
