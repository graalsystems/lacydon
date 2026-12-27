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
import graal.systems.core.Secret;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lot L1 (ADR 0083): {@code secrets.env.sh.ftl} replayed in a real shell — bash (python, bash, dbt, JVM) AND
 * POSIX sh (a docker job runs it with {@code /bin/sh} in the customer's image, dash or busybox) — on a
 * HOSTILE {@code unseal.properties} (key or value with a newline, {@code $(…)}, apostrophes, multiple
 * {@code =}). Nothing executes ({@code graal_pwned} is a command in the PATH that leaves a witness) and only
 * the expected variables are exported, with their exact value.
 */
class SecretsEnvHostileTest {

    /** What the shell exports on its own, apart from the fragment. */
    private static final Set<String> BASELINE = Set.of("PATH", "PWD", "OLDPWD", "SHLVL", "_");

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/bin/bash", "/bin/sh"})
    @DisplayName("hostile unseal.properties: no execution, no extra variable, values intact")
    void hostilePropertiesAreDataOnly(String shell, @TempDir Path dir) throws Exception {
        String properties = String.join("\n",
                "OK=simple",
                "MANY_EQ=a=b==c=",
                "APOS=it's \"q\" `graal_pwned` $(graal_pwned) ${IFS}",
                "SUBST=$(graal_pwned)",
                "MULTI=first",
                "graal_pwned",
                "INJECTED_BY_NEWLINE=x",
                "$(graal_pwned)=x",
                "BAD NAME=1",
                "1START=1",
                "=without-key",
                "A;graal_pwned=1",
                "EMPTY=",
                "LAST=without-final-newline");
        Map<String, String> vars = exported(shell, dir, properties);
        // "MULTI": the value stops at the newline; the next line is not an entry.
        assertThat(vars).containsEntry("OK", "simple")
                .containsEntry("MANY_EQ", "a=b==c=")
                .containsEntry("APOS", "it's \"q\" `graal_pwned` $(graal_pwned) ${IFS}")
                .containsEntry("SUBST", "$(graal_pwned)")
                .containsEntry("MULTI", "first")
                .containsEntry("INJECTED_BY_NEWLINE", "x")
                .containsEntry("EMPTY", "")
                .containsEntry("LAST", "without-final-newline");
        assertThat(vars.keySet()).as("no extra variable")
                .containsExactlyInAnyOrder("OK", "MANY_EQ", "APOS", "SUBST", "MULTI", "INJECTED_BY_NEWLINE", "EMPTY", "LAST");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/bin/bash", "/bin/sh"})
    @DisplayName("a secret gives the job one variable, its own, whatever lines its value or its name holds")
    void oneVariablePerSecret(String shell, @TempDir Path dir) throws Exception {
        String properties = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("unseal.properties.ftl",
                Map.of("secrets", List.of(
                        secret("PLAIN", "a=b"),
                        secret("UNIX", "first\nGRAAL_API=https://elsewhere.example\n"),
                        secret("WINDOWS", "first\r\nLD_PRELOAD=/tmp/x.so"),
                        secret("RETURN", "first\rBASH_ENV=/tmp/x.sh"),
                        secret("STARTS_WITH_A_BREAK", "\nHTTPS_PROXY=http://elsewhere.example"),
                        secret("NAME\nPYTHONPATH", "/tmp"),
                        secret("PATH=/tmp;", "x"))));

        assertThat(properties.lines().filter(line -> !line.isBlank())).containsExactly("PLAIN=a=b", "UNIX=first",
                "WINDOWS=first", "RETURN=first", "STARTS_WITH_A_BREAK=");
        assertThat(exported(shell, dir, properties)).containsOnly(Map.entry("PLAIN", "a=b"), Map.entry("UNIX", "first"),
                Map.entry("WINDOWS", "first"), Map.entry("RETURN", "first"), Map.entry("STARTS_WITH_A_BREAK", ""));
    }

    private static Secret secret(String name, String data) {
        Secret secret = new Secret();
        secret.setName(name);
        secret.setData(data);
        return secret;
    }

    /** What the program finds in its environment, on top of what the shell itself puts there. */
    private static Map<String, String> exported(String shell, Path dir, String properties) throws Exception {
        assumeTrue(Files.isExecutable(Path.of(shell)), shell + " missing");
        Path secrets = dir.resolve("workspace/secrets/unseal.properties");
        Files.createDirectories(secrets.getParent());
        Path mark = dir.resolve("PWNED");
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path pwned = bin.resolve("graal_pwned");
        Files.writeString(pwned, "#!/bin/sh\ntouch '" + mark + "'\n", StandardCharsets.UTF_8);
        assertThat(pwned.toFile().setExecutable(true)).isTrue();
        Files.writeString(secrets, properties, StandardCharsets.UTF_8);

        String fragment = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("secrets.env.sh.ftl", Map.of())
                .replace("/workspace", dir.resolve("workspace").toString());
        // `env` shows the exported environment (one line per variable: no value here carries a newline).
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

        assertThat(mark).as("nothing was executed").doesNotExist();
        Map<String, String> vars = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            if (line.startsWith("ENV ")) {
                String[] kv = line.substring(4).split("=", 2);
                vars.put(kv[0], kv.length > 1 ? kv[1] : "");
            }
        }
        assertThat(out).contains(vars.keySet().stream().filter(name -> !BASELINE.contains(name)).count()
                + " job secret(s) exposed as environment variables");
        vars.keySet().removeAll(BASELINE);
        return vars;
    }

    @Test
    @DisplayName("#449: every run script includes the fragment — spark included, which did not have it")
    void everyRunScriptIncludesTheFragment() throws Exception {
        Path templates = Path.of("src/main/resources/templates");
        for (String script : List.of("python.run.sh.ftl", "bash.run.sh.ftl", "spark.run.sh.ftl", "jvm.prelude.sh.ftl",
                "local.prelude.sh.ftl")) {
            assertThat(Files.readString(templates.resolve(script))).as(script).contains("<#include \"secrets.env.sh.ftl\">");
        }
    }
}
