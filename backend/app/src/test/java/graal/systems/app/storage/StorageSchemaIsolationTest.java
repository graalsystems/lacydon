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
 * Un module de stockage n'ecrit que dans SON schema — correctif obligatoire du plan
 * ({@code docs/plan-relance.md} §2 : « schema faux dans {@code R2DbcInvoiceRepositoryAdapterImpl}
 * (s_system au lieu de s_billing) »).
 *
 * <p>Le SQL est ecrit a la main et qualifie par schema : rien ne rattrape une faute de frappe a la
 * compilation, et rien ne la rattrape non plus au demarrage — l'erreur n'apparait qu'au premier
 * appel de la methode fautive, en production. Trouve ici : {@code insert into s_system.invoice_item},
 * {@code delete from s_system.transaction}, {@code delete from s_system.subscription} — trois
 * tables qui vivent dans {@code s_billing}. Ce test fige la regle plutot que ces trois cas.</p>
 */
class StorageSchemaIsolationTest {

    private static final Path ROOT = Path.of(System.getProperty("rootroot.basedir", ".."));
    private static final Pattern SCHEMA = Pattern.compile("\\bs_([a-z]+)\\.");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^package\\s+([\\w.]+)\\s*;");

    /**
     * Paquet de stockage → le seul schema qu'il a le droit de citer.
     *
     * <p>Cle par PAQUET Java, et non plus par module Maven : la fusion des poms (C8) deplace les
     * fichiers de {@code <contexte>/extensions/jdbc-*} vers {@code app}, sans changer leur paquet.
     * Un chemin de module ecrit ici aurait fait tourner ce test a vide apres la fusion ; un paquet
     * absent le fait echouer.</p>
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
    @DisplayName("chaque paquet de stockage ne cite que son propre schema")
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
                offenders.add(ROOT.relativize(file) + " cite " + found + " au lieu de " + expected);
            }
        }

        assertThat(inspected).as("fichiers inspectes par paquet de stockage (aucun ne doit manquer)")
                .allSatisfy((pkg, count) -> assertThat(count).as(pkg).isPositive());
        assertThat(inspected.values().stream().mapToInt(Integer::intValue).sum()).as("fichiers inspectes").isGreaterThan(40);
        assertThat(offenders).isEmpty();
    }

    /** Toutes les sources principales du backend, quel que soit leur module Maven. */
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
