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
 * No TLS verification turned off in production code. Until 2026-10-05, six clients
 * trusted any certificate, inherited from the legacy code and flagged by TODOs:
 * the Keycloak admin ({@code disableTrustManager()} ×3), both S3 clients
 * ({@code TRUST_ALL_CERTIFICATES = TRUE}) and the Vault {@code RestTemplate} ("accept
 * everything" strategy + {@code NoopHostnameVerifier}). A private certificate is declared through the
 * JVM truststore; turning verification off opens the way to interception of administration credentials.
 * Reads the source, like {@code NoDiscardedErrorTest}: nothing at runtime signals a missing verification.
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
    @DisplayName("no TLS verification turned off (trust-all, neutral hostname verifier) in src/main")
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
                    for (String pattern : FORBIDDEN) {
                        // `-> true;` is only forbidden in a trust strategy (TrustStrategy);
                        // elsewhere, a constant predicate is legitimate.
                        if (pattern.equals("-> true;") && !line.contains("Trust")) {
                            continue;
                        }
                        if (line.contains(pattern)) {
                            found.add(file + ":" + (i + 1) + "  " + line);
                        }
                    }
                }
            }
        }
        assertThat(read).as("sources read (a guard that reads nothing would be green)").isGreaterThan(500);
        assertThat(found).as("TLS verifications turned off").isEmpty();
    }
}
