package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Utils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un nom de Service est un label DNS-1035 : une LETTRE d'abord, 63 caractères au plus (2026-10-03).
 * L'espace de travail s'appelait {@code <sig40>-workspace} : refusé par l'apiserver (422) dès que le
 * condensé commençait par un chiffre, soit environ 10 fois sur 16 (graal-20, k3d). Ce test lit TOUS les
 * gabarits qui déclarent un {@code kind: Service} et rend leur nom avec le pire cas : un identifiant UUID qui
 * commence par un chiffre, et pour {@code ${name}} le nom d'un espace dont le condensé commence par un chiffre.
 * Une variable inconnue dans un nom fait échouer le test : il faut l'ajouter ici, avec son pire cas.
 */
class ServiceNamesAreDns1035Test {

    private static final Pattern DNS_1035 = Pattern.compile("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
    private static final Path TEMPLATES = Path.of(System.getProperty("rootroot.basedir", "..")).resolve("app/src/main/resources/templates");
    private static final Pattern SERVICE_NAME = Pattern.compile("kind: Service[ \\t]*\\n[\\s\\S]*?\\n\\s+name: (\\S+)");

    /** Un identifiant d'espace dont le condensé commence par un chiffre : le cas qui cassait. */
    static String workspaceIdWithDigitFirst() {
        return IntStream.range(0, 1000).mapToObj(i -> "ws-test-" + i)
                .filter(id -> Character.isDigit(Utils.sig40(id).charAt(0)))
                .findFirst().orElseThrow();
    }

    private static String worstCase(String expression) {
        String uuid = "0" + UUID.randomUUID().toString().substring(1);
        String rendered = expression
                .replace("${name}", Utils.workspaceResourceName(workspaceIdWithDigitFirst()))
                // Le cluster Flink du run (RunFlinkCluster) : `fjm-<clé>`, la clé pouvant commencer par un chiffre.
                .replace("${fc.service}", RunFlinkCluster.serviceName(Utils.sig40(workspaceIdWithDigitFirst())))
                // La clé d'un run (sig40) : peut commencer par un chiffre (Service headless, ADR 0048).
                .replace("${key}", Utils.sig40(workspaceIdWithDigitFirst()))
                // Spark distribué (2026-10-10) : le Service du run, sur une clé qui commence par un chiffre.
                .replace("${sd.service}", SparkDistributedMode.serviceName(Utils.sig40(workspaceIdWithDigitFirst())))
                .replaceAll("\\$\\{[a-z]+\\.id}", uuid);
        assertThat(rendered).as("variable sans pire cas connu dans « %s »", expression).doesNotContain("${");
        return rendered;
    }

    @Test
    @DisplayName("tous les noms de Service rendus par les gabarits sont des labels DNS-1035, même avec un identifiant qui commence par un chiffre")
    void everyServiceNameIsADns1035Label() throws Exception {
        List<String> checked = new ArrayList<>();
        try (Stream<Path> files = Files.list(TEMPLATES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".ftl")).sorted().toList()) {
                Matcher m = SERVICE_NAME.matcher(Files.readString(file, StandardCharsets.UTF_8));
                while (m.find()) {
                    String name = worstCase(m.group(1));
                    assertThat(name).as("%s : %s", file.getFileName(), m.group(1)).matches(DNS_1035);
                    checked.add(file.getFileName() + " → " + name);
                }
            }
        }
        assertThat(checked).as("gabarits de Service trouvés").hasSizeGreaterThanOrEqualTo(9)
                .anySatisfy(c -> assertThat(c).startsWith("workspace.service.yaml.ftl"));
    }

    @Test
    @DisplayName("le nom d'un espace : ws-<sig40>, même quand le condensé commence par un chiffre")
    void workspaceNameStartsWithALetter() {
        String id = workspaceIdWithDigitFirst();
        assertThat(Utils.sig40(id).charAt(0)).isBetween('0', '9');
        assertThat(Utils.workspaceResourceName(id)).startsWith("ws-").hasSize(43).matches(DNS_1035);
    }
}
