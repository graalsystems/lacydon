package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Native workstream (ADR 0107): the inventory of the conditions that Spring AOT would FREEZE at build time.
 *
 * <p>A condition on a PROPERTY ({@code @ConditionalOnProperty}, {@code @ConditionalOnBooleanProperty},
 * {@code @ConditionalOnEnabledTracingExport}, {@code @ConditionalOnExpression}, {@code @Profile}, and a
 * homegrown {@code @Conditional} that reads the environment; written short or qualified) is evaluated when the bean graph is built:
 * at startup on the JVM, but AT BUILD TIME for AOT and a native image, where the chart can no longer change anything.
 * This ratchet lists them ({@value #INVENTORY}) and can only go down: a new condition on a property makes
 * the build fail (set it as {@code @RuntimeFlag}, or add it by hand with a justification); a removed
 * condition must leave the list ({@code GAPS_UPDATE=true}). Conditions that do not depend on the
 * environment ({@code @ConditionalOnClass}, {@code @ConditionalOnMissingBean}) give the same answer at build
 * and at runtime: they are not counted.</p>
 *
 * <p>Read in the SOURCE, like {@code NoBlockingCallOnEventLoopTest}: one line per occurrence,
 * {@code <path> <TAB> <annotation, collapsed whitespace>}, suffixed with {@code #n} if the same text recurs in the
 * file.</p>
 */
@Guard
class AotFrozenConditionsTest {

    static final String INVENTORY = "src/test/resources/aot/conditions-figees.txt";

    private static final Path MAIN = Path.of("src/main/java");
    private static final Pattern CONDITION = Pattern.compile(
            "@(?:[\\w.]+\\.)?(ConditionalOnProperty|ConditionalOnBooleanProperty|ConditionalOnEnabledTracingExport"
                    + "|ConditionalOnExpression|Conditional|Profile)\\b(\\([^)]*\\))?");

    static List<String> observed() throws IOException {
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                // Without the comments: a javadoc that QUOTES an annotation is not a condition.
                String source = Files.readString(file, StandardCharsets.UTF_8)
                        .replaceAll("(?s)/\\*.*?\\*/", " ")
                        .replaceAll("//[^\\n]*", " ");
                Matcher matcher = CONDITION.matcher(source);
                Map<String, Integer> seen = new HashMap<>();
                while (matcher.find()) {
                    // The simple name, whether the annotation is written short or qualified (MlflowStoreConfig).
                    String text = ("@" + matcher.group(1) + (matcher.group(2) == null ? "" : matcher.group(2))).replaceAll("\\s+", " ");
                    int n = seen.merge(text, 1, Integer::sum);
                    String path = MAIN.relativize(file).toString().replace('\\', '/');
                    lines.add(path + "\t" + text + (n > 1 ? " #" + n : ""));
                }
            }
        }
        return lines;
    }

    @Test
    @DisplayName("property conditions (frozen by AOT at build time) can only decrease")
    void frozenConditionsCanOnlyGoDown() throws IOException {
        List<String> observed = observed();
        assertThat(observed).as("the scan does read the source").isNotEmpty();
        Ratchet.check("Conditions frozen at build time (AOT)", Path.of(INVENTORY), observed);
    }
}
