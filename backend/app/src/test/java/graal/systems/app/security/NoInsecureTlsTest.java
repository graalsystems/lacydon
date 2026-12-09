package graal.systems.app.security;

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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Aucune vérification TLS coupée dans le code de production. Jusqu'au 2026-10-05, six clients
 * faisaient confiance à n'importe quel certificat, hérités du legacy et signalés par des TODO :
 * l'admin Keycloak ({@code disableTrustManager()} ×3), les deux clients S3
 * ({@code TRUST_ALL_CERTIFICATES = TRUE}) et le {@code RestTemplate} du Vault (stratégie « tout
 * accepter » + {@code NoopHostnameVerifier}). Un certificat privé se déclare par le truststore de
 * la JVM ; couper la vérification ouvre l'interception des identifiants d'administration. Lit la
 * source, comme {@code NoDiscardedErrorTest} : rien à l'exécution ne signale une vérification absente.
 */
class NoInsecureTlsTest {

    private static final List<String> FORBIDDEN = List.of(
            "disableTrustManager(",
            "TRUST_ALL_CERTIFICATES",
            "NoopHostnameVerifier",
            "InsecureTrustManagerFactory",
            "TrustAllStrategy",
            "-> true;");

    @Test
    @DisplayName("aucune vérification TLS coupée (trust-all, hostname verifier neutre) dans src/main")
    void noTlsVerificationIsDisabled() throws IOException {
        List<String> found = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                read++;
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) {
                        continue;
                    }
                    for (String motif : FORBIDDEN) {
                        // `-> true;` n'est interdit que dans une stratégie de confiance (TrustStrategy) ;
                        // ailleurs, un prédicat constant est légitime.
                        if (motif.equals("-> true;") && !line.contains("Trust")) {
                            continue;
                        }
                        if (line.contains(motif)) {
                            found.add(file + ":" + (i + 1) + "  " + line);
                        }
                    }
                }
            }
        }
        assertThat(read).as("sources lues (un garde qui ne lit rien serait vert)").isGreaterThan(500);
        assertThat(found).as("vérifications TLS coupées").isEmpty();
    }
}
