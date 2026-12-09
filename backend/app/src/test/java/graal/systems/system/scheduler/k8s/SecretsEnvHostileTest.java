package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lot L1 (ADR 0083) : {@code secrets.env.sh.ftl} rejoué en vrai shell — bash (python, bash, dbt, JVM) ET
 * sh POSIX (un job docker l'exécute par {@code /bin/sh} dans l'image du client, dash ou busybox) — sur un
 * {@code unseal.properties} HOSTILE (clé ou valeur avec saut de ligne, {@code $(…)}, apostrophes, {@code =}
 * multiples). Rien ne s'exécute ({@code graal_pwned} est une commande du PATH qui pose un témoin) et seules
 * les variables attendues sont exportées, avec leur valeur exacte.
 */
class SecretsEnvHostileTest {

    /** Ce que le shell exporte de lui-même, hors fragment. */
    private static final Set<String> BASELINE = Set.of("PATH", "PWD", "OLDPWD", "SHLVL", "_");

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/bin/bash", "/bin/sh"})
    @DisplayName("unseal.properties hostile : aucune exécution, aucune variable en trop, valeurs intactes")
    void hostilePropertiesAreDataOnly(String shell, @TempDir Path dir) throws Exception {
        assumeTrue(Files.isExecutable(Path.of(shell)), shell + " absent");
        Path secrets = dir.resolve("workspace/secrets/unseal.properties");
        Files.createDirectories(secrets.getParent());
        Path mark = dir.resolve("PWNED");
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path pwned = bin.resolve("graal_pwned");
        Files.writeString(pwned, "#!/bin/sh\ntouch '" + mark + "'\n", StandardCharsets.UTF_8);
        assertThat(pwned.toFile().setExecutable(true)).isTrue();
        String properties = String.join("\n",
                "OK=simple",
                "MANY_EQ=a=b==c=",
                "APOS=it's \"q\" `graal_pwned` $(graal_pwned) ${IFS}",
                "SUBST=$(graal_pwned)",
                "MULTI=premiere",
                "graal_pwned",
                "INJECTED_BY_NEWLINE=x",
                "$(graal_pwned)=x",
                "BAD NAME=1",
                "1START=1",
                "=sans-cle",
                "A;graal_pwned=1",
                "EMPTY=",
                "LAST=sans-saut-final");
        Files.writeString(secrets, properties, StandardCharsets.UTF_8);

        String fragment = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("secrets.env.sh.ftl", Map.of())
                .replace("/workspace", dir.resolve("workspace").toString());
        // `env` affiche l'environnement exporté (une ligne par variable : aucune valeur ici ne porte de saut de ligne).
        String script = fragment + "\nenv | LC_ALL=C sort | sed 's/^/ENV /'\n";
        Path file = dir.resolve("run.sh");
        Files.writeString(file, script, StandardCharsets.UTF_8);

        ProcessBuilder builder = new ProcessBuilder(shell, file.toString()).directory(dir.toFile())
                .redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().put("PATH", bin + ":/usr/bin:/bin");
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(out).isZero();

        assertThat(mark).as("rien ne s'est exécuté").doesNotExist();
        Map<String, String> vars = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            if (line.startsWith("ENV ")) {
                String[] kv = line.substring(4).split("=", 2);
                vars.put(kv[0], kv.length > 1 ? kv[1] : "");
            }
        }
        // "MULTI" : la valeur s'arrête au saut de ligne ; la ligne suivante n'est pas une entrée.
        assertThat(vars).containsEntry("OK", "simple")
                .containsEntry("MANY_EQ", "a=b==c=")
                .containsEntry("APOS", "it's \"q\" `graal_pwned` $(graal_pwned) ${IFS}")
                .containsEntry("SUBST", "$(graal_pwned)")
                .containsEntry("MULTI", "premiere")
                .containsEntry("INJECTED_BY_NEWLINE", "x")
                .containsEntry("EMPTY", "")
                .containsEntry("LAST", "sans-saut-final");
        assertThat(out).contains("8 secret(s) du job exposé(s) en variables d'environnement");
        Set<String> exported = new TreeSet<>(vars.keySet());
        exported.removeAll(BASELINE);
        assertThat(exported).as("aucune variable en trop")
                .containsExactlyInAnyOrder("OK", "MANY_EQ", "APOS", "SUBST", "MULTI", "INJECTED_BY_NEWLINE", "EMPTY", "LAST");
    }

    @Test
    @DisplayName("#449 : chaque script de run inclut le fragment — spark compris, qui ne l'avait pas")
    void everyRunScriptIncludesTheFragment() throws Exception {
        Path templates = Path.of("src/main/resources/templates");
        for (String script : List.of("python.run.sh.ftl", "bash.run.sh.ftl", "spark.run.sh.ftl", "jvm.prelude.sh.ftl",
                "local.prelude.sh.ftl")) {
            assertThat(Files.readString(templates.resolve(script))).as(script).contains("<#include \"secrets.env.sh.ftl\">");
        }
    }
}
