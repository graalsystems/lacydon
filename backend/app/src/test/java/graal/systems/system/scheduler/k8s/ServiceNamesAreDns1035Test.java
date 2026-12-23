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
 * A Service name is a DNS-1035 label: a LETTER first, at most 63 characters (2026-10-03).
 * The workspace was called {@code <sig40>-workspace}: refused by the apiserver (422) as soon as the
 * digest started with a digit, i.e. about 10 times out of 16 (graal-20, k3d). This test reads ALL the
 * templates that declare a {@code kind: Service} and renders their name with the worst case: a UUID identifier that
 * starts with a digit, and for {@code ${name}} the name of a workspace whose digest starts with a digit.
 * An unknown variable in a name fails the test: it must be added here, with its worst case.
 */
class ServiceNamesAreDns1035Test {

    private static final Pattern DNS_1035 = Pattern.compile("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
    private static final Path TEMPLATES = Path.of(System.getProperty("rootroot.basedir", "..")).resolve("app/src/main/resources/templates");
    private static final Pattern SERVICE_NAME = Pattern.compile("kind: Service[ \\t]*\\n[\\s\\S]*?\\n\\s+name: (\\S+)");

    /** A workspace identifier whose digest starts with a digit: the case that broke. */
    static String workspaceIdWithDigitFirst() {
        return IntStream.range(0, 1000).mapToObj(i -> "ws-test-" + i)
                .filter(id -> Character.isDigit(Utils.sig40(id).charAt(0)))
                .findFirst().orElseThrow();
    }

    private static String worstCase(String expression) {
        String uuid = "0" + UUID.randomUUID().toString().substring(1);
        String rendered = expression
                .replace("${name}", Utils.workspaceResourceName(workspaceIdWithDigitFirst()))
                // The run's Flink cluster (RunFlinkCluster): `fjm-<key>`, the key possibly starting with a digit.
                .replace("${fc.service}", RunFlinkCluster.serviceName(Utils.sig40(workspaceIdWithDigitFirst())))
                // A run's key (sig40): may start with a digit (headless Service, ADR 0048).
                .replace("${key}", Utils.sig40(workspaceIdWithDigitFirst()))
                // Distributed Spark (2026-10-10): the run's Service, on a key that starts with a digit.
                .replace("${sd.service}", SparkDistributedMode.serviceName(Utils.sig40(workspaceIdWithDigitFirst())))
                .replaceAll("\\$\\{[a-z]+\\.id}", uuid);
        assertThat(rendered).as("variable with no known worst case in '%s'", expression).doesNotContain("${");
        return rendered;
    }

    @Test
    @DisplayName("all Service names rendered by the templates are DNS-1035 labels, even with an id that starts with a digit")
    void everyServiceNameIsADns1035Label() throws Exception {
        List<String> checked = new ArrayList<>();
        try (Stream<Path> files = Files.list(TEMPLATES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".ftl")).sorted().toList()) {
                Matcher m = SERVICE_NAME.matcher(Files.readString(file, StandardCharsets.UTF_8));
                while (m.find()) {
                    String name = worstCase(m.group(1));
                    assertThat(name).as("%s: %s", file.getFileName(), m.group(1)).matches(DNS_1035);
                    checked.add(file.getFileName() + " → " + name);
                }
            }
        }
        assertThat(checked).as("Service templates found").hasSizeGreaterThanOrEqualTo(9)
                .anySatisfy(c -> assertThat(c).startsWith("workspace.service.yaml.ftl"));
    }

    @Test
    @DisplayName("the name of a workspace: ws-<sig40>, even when the digest starts with a digit")
    void workspaceNameStartsWithALetter() {
        String id = workspaceIdWithDigitFirst();
        assertThat(Utils.sig40(id).charAt(0)).isBetween('0', '9');
        assertThat(Utils.workspaceResourceName(id)).startsWith("ws-").hasSize(43).matches(DNS_1035);
    }
}
