package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a {@code dbt} job is allowed to ask for: its commands and its adapter (decision D1,
 * wave v1.1; record {@code docs/design/run-orchestrator.md} §3.6).
 *
 * <h2>Commands</h2>
 * <p>{@code options.command} carries a dbt command or a <strong>sequence</strong> of commands
 * separated by spaces, commas, semicolons or {@code +}: {@code "run test"} runs
 * {@code dbt run} then {@code dbt test} in the same pod, and stops at the first one that fails. Empty:
 * {@code build}. Only the commands of {@link #ALLOWED} pass: a command outside the list
 * ({@code deps} pulls packages from the internet, which {@code graal-run} does not have; {@code docs serve}
 * opens
 * a server) is refused when the job is written, with 400 {@code INVALID_DEFINITION}, instead of failing
 * in the pod.</p>
 *
 * <h2>Adapters</h2>
 * <p>The {@code dbt} image ({@code runtime-images/dbt}) carries {@code dbt-postgres}, {@code dbt-trino} and,
 * since
 * 2026-11-04, {@code dbt-duckdb} (a standalone project, without a warehouse: the public example {@code
 * dbt_examples}).
 * Another adapter (BigQuery, Snowflake, Redshift, Spark…) is a feature that exists and that this
 * installation does not have: 501 {@code feature_disabled} ({@code dbt-adapter/<name>}), rule 2. Empty:
 * accepted (it is the {@code type} of the project's {@code profiles.yml} that chooses, and dbt fails naming
 * it if it is missing).</p>
 */
public final class DbtCommands {

    /** The dbt commands that a run can chain. */
    public static final Set<String> ALLOWED = Set.of("build", "run", "test", "seed", "snapshot", "compile", "parse", "debug", "list", "ls");

    /**
     * The two-word commands (lot L4, ADR 0083 §4): {@code source freshness} (source freshness,
     * produces {@code sources.json}) and {@code docs generate} (manifest and catalog; neither server nor
     * network). The first word alone ({@code source}, {@code docs}) is not a command; {@code docs serve}
     * remains refused. The next word is read with the command: {@code "source freshness"} is ONE command.
     */
    public static final Set<String> COMPOUND = Set.of("source freshness", "docs generate");

    /** The adapters present in the {@code dbt} image. */
    public static final Set<String> ADAPTERS = Set.of("postgres", "trino", "duckdb");

    /** The command of a job whose {@code command} is empty. */
    public static final String DEFAULT = "build";

    private DbtCommands() {
    }

    /**
     * The commands, in order.
     *
     * @throws IllegalArgumentException a command outside {@link #ALLOWED}, with its name
     */
    public static List<String> parse(String command) {
        List<String> commands = new ArrayList<>();
        if (StringUtils.isBlank(command)) {
            commands.add(DEFAULT);
            return commands;
        }
        String[] parts = command.trim().split("[\\s,;+]+");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                continue;
            }
            String normalized = part.toLowerCase(Locale.ROOT);
            if (i + 1 < parts.length && COMPOUND.contains(normalized + " " + parts[i + 1].toLowerCase(Locale.ROOT))) {
                commands.add(normalized + " " + parts[i + 1].toLowerCase(Locale.ROOT));
                i++;
                continue;
            }
            if (!ALLOWED.contains(normalized)) {
                throw new IllegalArgumentException("dbt command '" + part + "' not allowed (expected: "
                        + String.join(", ", java.util.stream.Stream.concat(ALLOWED.stream(), COMPOUND.stream()).sorted().toList()) + ")");
            }
            commands.add(normalized);
        }
        if (commands.isEmpty()) {
            commands.add(DEFAULT);
        }
        return commands;
    }

    /** 501 {@code feature_disabled} for an adapter that the image does not have. */
    public static void checkAdapter(String adapter) {
        if (StringUtils.isNotBlank(adapter) && !ADAPTERS.contains(adapter.trim().toLowerCase(Locale.ROOT))) {
            throw new FeatureDisabledException("dbt-adapter/" + adapter.trim().toLowerCase(Locale.ROOT));
        }
    }

    private static final java.util.regex.Pattern PROJECT_DIR = java.util.regex.Pattern.compile("^/[A-Za-z0-9._/-]{1,255}$");

    /** An acceptable {@code project_dir}: absolute path in the image, safe characters, no {@code ..} segment. */
    public static boolean isProjectDir(String projectDir) {
        String dir = projectDir == null ? "" : projectDir.trim();
        return PROJECT_DIR.matcher(dir).matches() && java.util.Arrays.stream(dir.split("/")).noneMatch(".."::equals);
    }
}
