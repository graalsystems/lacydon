package graal.systems.app.contract;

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
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Une création qui répond 201 doit être DÉCLARÉE à 201 par le contrat (2026-10-03).
 *
 * <p>Mesuré ce jour-là : 45 méthodes de handler répondent {@code ServerResponse.created(…)}, et 41
 * de leurs opérations n'annonçaient que {@code 200} — un client généré depuis {@code merged.yaml}
 * attendait un code que l'API n'envoie jamais (dette 14, qui ne visait que {@code createProject}).
 * Le contrat déclare désormais {@code 201} (avec {@code Location}) en plus du {@code 200}
 * historique, addition pure.</p>
 *
 * <p>Le test LIT LES SOURCES : chaque méthode {@code public Mono<ServerResponse> x(ServerRequest)}
 * dont le corps appelle {@code .created(} doit figurer dans {@code contract/creations-201.tsv}, avec
 * l'{@code operationId} qu'elle sert (ou « - » pour une route hors contrat, dette 52), et cette
 * opération doit déclarer {@code 201}. Un nouveau {@code created()} non déclaré fait échouer le build.</p>
 */
class CreationsDeclare201Test {

    private static final Path SOURCES = Path.of(System.getProperty("rootroot.basedir", ".."))
            .resolve("app/src/main/java");
    private static final Pattern HANDLER = Pattern.compile("public Mono<ServerResponse> (\\w+)\\(ServerRequest \\w+\\)\\s*\\{");
    private static final Pattern CREATED = Pattern.compile("\\.created\\(");

    @Test
    @DisplayName("chaque created() d'un handler est inventorié, et son opération déclare 201")
    void everyCreationIsDeclared() throws Exception {
        Map<String, String> table = table();
        TreeSet<String> found = createdHandlers();

        assertThat(found).as("méthodes qui répondent 201 absentes de contract/creations-201.tsv")
                .isSubsetOf(table.keySet());
        assertThat(table.keySet()).as("lignes de contract/creations-201.tsv sans created() dans le code")
                .isSubsetOf(found);

        Map<String, List<String>> responses = responsesByOperation();
        List<String> missing = new ArrayList<>();
        table.forEach((method, operation) -> {
            if ("-".equals(operation)) {
                return;
            }
            List<String> codes = responses.get(operation);
            if (codes == null) {
                missing.add(method + " → " + operation + " (operationId inconnu)");
            } else if (!codes.contains("201")) {
                missing.add(method + " → " + operation + " " + codes);
            }
        });
        assertThat(missing).as("opérations servies en 201 sans 201 au contrat").isEmpty();
    }

    private static TreeSet<String> createdHandlers() throws Exception {
        TreeSet<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                if (!source.contains(".created(")) {
                    continue;
                }
                String type = SOURCES.relativize(file).toString().replace('\\', '/').replace('/', '.').replaceAll("\\.java$", "");
                Matcher m = HANDLER.matcher(source);
                while (m.find()) {
                    if (CREATED.matcher(body(source, m.end())).find()) {
                        found.add(type + "#" + m.group(1));
                    }
                }
            }
        }
        return found;
    }

    /** Le corps de la méthode : de l'accolade ouvrante (déjà lue) à sa fermante. */
    private static String body(String source, int start) {
        int depth = 1;
        int i = start;
        while (depth > 0 && i < source.length()) {
            char c = source.charAt(i++);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return source.substring(start, i);
    }

    private static Map<String, String> table() throws Exception {
        Map<String, String> table = new LinkedHashMap<>();
        try (InputStream in = CreationsDeclare201Test.class.getClassLoader().getResourceAsStream("contract/creations-201.tsv")) {
            assertThat(in).as("contract/creations-201.tsv").isNotNull();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] cells = line.split("\t");
                table.put(cells[0].trim(), cells[1].trim());
            }
        }
        return table;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> responsesByOperation() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = CreationsDeclare201Test.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        Map<String, List<String>> responses = new LinkedHashMap<>();
        ((Map<String, Object>) merged.get("paths")).values().forEach(item ->
                ((Map<String, Object>) item).values().forEach(op -> {
                    if (op instanceof Map<?, ?> operation && operation.get("operationId") instanceof String id) {
                        Map<Object, Object> codes = (Map<Object, Object>) operation.get("responses");
                        responses.put(id, codes == null ? List.of() : codes.keySet().stream().map(String::valueOf).toList());
                    }
                }));
        return responses;
    }
}
