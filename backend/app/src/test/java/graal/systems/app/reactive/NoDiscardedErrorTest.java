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
 * A {@code Mono.error(...)} (or {@code Flux.error(...)}) written as a STATEMENT, with no {@code return}
 * and no chain, does nothing: the error is built then thrown away, and the code carries on as if the check
 * had passed. Measured on 2026-10-03 in four managers (jobs, workspaces, warehouses, streams):
 * "type can not be changed" never refused anything, a PATCH changed the type silently. Reads the
 * source, like {@link NoBlockingCallOnEventLoopTest}: a unit test does not see a missing refusal.
 */
class NoDiscardedErrorTest {

    @Test
    @DisplayName("no Mono.error / Flux.error as a statement (built then discarded)")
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
                    // a STATEMENT starts after ";", "{" or "}"; after "->", "return",
                    // "(" or ",", it is a value (lambda, argument) and that is correct
                    boolean statementStart = previous.endsWith(";") || previous.endsWith("{") || previous.endsWith("}");
                    if (statementStart && (line.startsWith("Mono.error(") || line.startsWith("Flux.error("))) {
                        found.add(file + ":" + (i + 1) + "  " + line);
                    }
                    previous = line;
                }
            }
        }
        assertThat(read).as("sources read (a guard that reads nothing would be green)").isGreaterThan(500);
        assertThat(found).as("errors built then discarded").isEmpty();
    }
}
