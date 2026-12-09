package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Garde;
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
 * Chantier natif (ADR 0107) : l'inventaire des conditions que l'AOT de Spring FIGERAIT au build.
 *
 * <p>Une condition sur une PROPRIÉTÉ ({@code @ConditionalOnProperty}, {@code @ConditionalOnBooleanProperty},
 * {@code @ConditionalOnEnabledTracingExport}, {@code @ConditionalOnExpression}, {@code @Profile}, et une
 * {@code @Conditional} maison qui lit l'environnement ; écrite courte ou qualifiée) est évaluée quand le graphe des beans se construit :
 * au démarrage sur la JVM, mais AU BUILD pour l'AOT et une image native, où le chart ne peut plus rien y changer.
 * Ce cliquet les liste ({@value #INVENTORY}) et ne peut que baisser : une nouvelle condition sur propriété fait
 * échouer le build (la poser en {@code @RuntimeFlag}, ou l'inscrire à la main en le justifiant) ; une condition
 * retirée doit quitter la liste ({@code ECARTS_UPDATE=true}). Les conditions qui ne dépendent pas de
 * l'environnement ({@code @ConditionalOnClass}, {@code @ConditionalOnMissingBean}) donnent la même réponse au build
 * et à l'exécution : elles ne sont pas comptées.</p>
 *
 * <p>Lu dans la SOURCE, comme {@code NoBlockingCallOnEventLoopTest} : une ligne par occurrence,
 * {@code <chemin> <TAB> <annotation, espaces réduits>}, suffixée {@code #n} si le même texte revient dans le
 * fichier.</p>
 */
@Garde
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
                // Sans les commentaires : une javadoc qui CITE une annotation n'est pas une condition.
                String source = Files.readString(file, StandardCharsets.UTF_8)
                        .replaceAll("(?s)/\\*.*?\\*/", " ")
                        .replaceAll("//[^\\n]*", " ");
                Matcher matcher = CONDITION.matcher(source);
                Map<String, Integer> seen = new HashMap<>();
                while (matcher.find()) {
                    // Le nom simple, que l'annotation soit écrite courte ou qualifiée (MlflowStoreConfig).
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
    @DisplayName("les conditions sur propriété (figées par l'AOT au build) ne peuvent que baisser")
    void frozenConditionsCanOnlyGoDown() throws IOException {
        List<String> observed = observed();
        assertThat(observed).as("le balayage lit bien la source").isNotEmpty();
        Ratchet.check("Conditions figées au build (AOT)", Path.of(INVENTORY), observed);
    }
}
