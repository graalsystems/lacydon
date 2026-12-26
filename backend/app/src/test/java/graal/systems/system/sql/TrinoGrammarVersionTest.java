package graal.systems.system.sql;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link graal.systems.system.ReadTables} reads a statement with the grammar of the engine that runs it (ADR 0131): the two move
 * together. The chart's image is built from {@code runtime-images/trino} (its tag is a commit), so the engine's
 * version is read there, and in the default the platform declares for a dedicated engine.
 */
class TrinoGrammarVersionTest {

    private static String first(String file, String regex) throws IOException {
        Matcher matcher = Pattern.compile(regex).matcher(Files.readString(Path.of(file)));
        assertThat(matcher.find()).as("%s in %s", regex, file).isTrue();
        return matcher.group(1);
    }

    @Test
    @DisplayName("trino-grammar has the version of the engine image")
    void grammarFollowsTheEngine() throws IOException {
        String grammar = first("pom.xml", "<artifactId>trino-grammar</artifactId>\\s*<version>([^<]+)</version>");

        assertThat(first("../../runtime-images/trino/Dockerfile", "(?m)^ARG BASE=trinodb/trino:(\\d+)@")).isEqualTo(grammar);
        assertThat(first("src/main/resources/application.yml", "GRAAL_DATAWAREHOUSE_MANAGED_TRINO_VERSION:(\\d+)")).isEqualTo(grammar);
    }
}
