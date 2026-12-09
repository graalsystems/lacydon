package graal.systems.app.reactive;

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
 * Un {@code Mono.error(...)} (ou {@code Flux.error(...)}) écrit comme une INSTRUCTION, sans {@code return}
 * ni chaîne, ne fait rien : l'erreur est construite puis jetée, et le code continue comme si le contrôle
 * était passé. Mesuré le 2026-10-03 dans quatre managers (jobs, espaces de travail, entrepôts, flux) :
 * « type can not be changed » n'a jamais rien refusé, un PATCH changeait le type en silence. Lit la
 * source, comme {@link NoBlockingCallOnEventLoopTest} : un test unitaire ne voit pas un refus absent.
 */
class NoDiscardedErrorTest {

    @Test
    @DisplayName("aucun Mono.error / Flux.error en instruction (construit puis jeté)")
    void noErrorIsBuiltAndThrownAway() throws IOException {
        List<String> found = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                read++;
                String previous = "";
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.isEmpty() || line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) {
                        continue;
                    }
                    // une INSTRUCTION commence après « ; », « { » ou « } » ; après « -> », « return »,
                    // « ( » ou « , », c'est une valeur (lambda, argument) et c'est correct
                    boolean statementStart = previous.endsWith(";") || previous.endsWith("{") || previous.endsWith("}");
                    if (statementStart && (line.startsWith("Mono.error(") || line.startsWith("Flux.error("))) {
                        found.add(file + ":" + (i + 1) + "  " + line);
                    }
                    previous = line;
                }
            }
        }
        assertThat(read).as("sources lues (un garde qui ne lit rien serait vert)").isGreaterThan(500);
        assertThat(found).as("erreurs construites puis jetées").isEmpty();
    }
}
