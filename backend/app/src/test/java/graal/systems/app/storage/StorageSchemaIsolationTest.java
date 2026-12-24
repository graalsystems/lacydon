package graal.systems.app.storage;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A storage module only writes to ITS schema — mandatory fix of the plan
 * ({@code docs/relaunch-plan.md} §2: "wrong schema in {@code R2DbcInvoiceRepositoryAdapterImpl}
 * (s_system instead of s_billing)").
 *
 * <p>The SQL is written by hand and qualified by schema: nothing catches a typo at compile
 * time, and nothing catches it at startup either — the error only appears on the first
 * call of the faulty method, in production. Found here: {@code insert into s_system.invoice_item},
 * {@code delete from s_system.transaction}, {@code delete from s_system.subscription} — three
 * tables that live in {@code s_billing}. This test pins the rule rather than these three cases.</p>
 */
class StorageSchemaIsolationTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final Pattern SCHEMA = Pattern.compile("\\bs_([a-z]+)\\.");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^package\\s+([\\w.]+)\\s*;");

    /**
     * Storage package → the only schema it is allowed to mention.
     *
     * <p>Keyed by Java PACKAGE, and no longer by Maven module: the merge of the poms (C8) moves the
     * files from {@code <context>/extensions/jdbc-*} to {@code app}, without changing their package.
     * A module path written here would have made this test run on nothing after the merge; a missing
     * package makes it fail.</p>
     */
    private static final Map<String, String> EXPECTED = new LinkedHashMap<>(Map.of(
            "graal.systems.billing.jdbc", "s_billing",
            "graal.systems.firewall.storage.jdbc", "s_firewall",
            "graal.systems.iam.jdbc", "s_iam",
            "graal.systems.meta.jdbc", "s_meta",
            "graal.systems.notification.jdbc", "s_notification",
            "graal.systems.support.jdbc", "s_support",
            "graal.systems.system.storage.job.jdbc", "s_system",
            "graal.systems.system.storage.secret.jdbc", "s_system",
            "graal.systems.tenant.jdbc", "s_tenant"));

    @Test
    @DisplayName("each storage package only references its own schema")
    void everyStorageModuleStaysInItsOwnSchema() throws IOException {
        List<String> offenders = new ArrayList<>();
        Map<String, Integer> inspected = new LinkedHashMap<>();
        EXPECTED.keySet().forEach(pkg -> inspected.put(pkg, 0));

        for (Path file : mainSources()) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            Matcher declaration = PACKAGE.matcher(content);
            if (!declaration.find()) {
                continue;
            }
            String expected = EXPECTED.get(declaration.group(1));
            if (expected == null) {
                continue;
            }
            inspected.merge(declaration.group(1), 1, Integer::sum);
            Matcher matcher = SCHEMA.matcher(content);
            var found = new TreeSet<String>();
            while (matcher.find()) {
                found.add("s_" + matcher.group(1));
            }
            found.remove(expected);
            if (!found.isEmpty()) {
                offenders.add(ROOT.relativize(file) + " references " + found + " instead of " + expected);
            }
        }

        assertThat(inspected).as("files inspected per storage package (none must be missing)")
                .allSatisfy((pkg, count) -> assertThat(count).as(pkg).isPositive());
        assertThat(inspected.values().stream().mapToInt(Integer::intValue).sum()).as("files inspectes").isGreaterThan(40);
        assertThat(offenders).isEmpty();
    }

    /** All the main sources of the backend, whatever their Maven module. */
    private static List<Path> mainSources() throws IOException {
        try (Stream<Path> walk = Files.walk(ROOT)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/java/"))
                    .filter(p -> !p.toString().contains("/target/"))
                    .toList();
        }
    }
}
