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
 * Ce qu'un job {@code dbt} a le droit de demander : ses commandes et son adaptateur (décision D1,
 * vague v1.1 ; fiche {@code docs/design/orchestrateur-runs.md} §3.6).
 *
 * <h2>Commandes</h2>
 * <p>{@code options.command} porte une commande dbt ou une <strong>suite</strong> de commandes
 * séparées par des espaces, virgules, points-virgules ou {@code +} : {@code "run test"} lance
 * {@code dbt run} puis {@code dbt test} dans le même pod, et s'arrête à la première qui échoue. Vide :
 * {@code build}. Seules les commandes de {@link #ALLOWED} passent : une commande hors liste
 * ({@code deps} tire des paquets d'internet, que {@code graal-run} n'a pas ; {@code docs serve} ouvre
 * un serveur) est refusée à l'écriture du job, en 400 {@code INVALID_DEFINITION}, au lieu d'échouer
 * dans le pod.</p>
 *
 * <h2>Adaptateurs</h2>
 * <p>L'image {@code dbt} ({@code runtime-images/dbt}) porte {@code dbt-postgres}, {@code dbt-trino} et, depuis le
 * 2026-11-04, {@code dbt-duckdb} (un projet autonome, sans entrepôt : l'exemple public {@code dbt_examples}).
 * Un autre adaptateur (BigQuery, Snowflake, Redshift, Spark…) est une fonction qui existe et que cette
 * installation n'a pas : 501 {@code feature_disabled} ({@code dbt-adapter/<nom>}), règle 2. Vide :
 * accepté (c'est le {@code type} du {@code profiles.yml} du projet qui choisit, et dbt échoue en le
 * nommant s'il manque).</p>
 */
public final class DbtCommands {

    /** Les commandes dbt qu'un run peut enchaîner. */
    public static final Set<String> ALLOWED = Set.of("build", "run", "test", "seed", "snapshot", "compile", "parse", "debug", "list", "ls");

    /**
     * Les commandes à deux mots (lot L4, ADR 0083 §4) : {@code source freshness} (fraîcheur des sources,
     * produit {@code sources.json}) et {@code docs generate} (manifest et catalogue ; ni serveur ni
     * réseau). Le premier mot seul ({@code source}, {@code docs}) n'est pas une commande ; {@code docs serve}
     * reste refusé. Le mot suivant est lu avec la commande : {@code "source freshness"} est UNE commande.
     */
    public static final Set<String> COMPOUND = Set.of("source freshness", "docs generate");

    /** Les adaptateurs présents dans l'image {@code dbt}. */
    public static final Set<String> ADAPTERS = Set.of("postgres", "trino", "duckdb");

    /** La commande d'un job dont {@code command} est vide. */
    public static final String DEFAULT = "build";

    private DbtCommands() {
    }

    /**
     * Les commandes, dans l'ordre.
     *
     * @throws IllegalArgumentException une commande hors de {@link #ALLOWED}, avec son nom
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
                throw new IllegalArgumentException("commande dbt « " + part + " » non autorisée (attendu : "
                        + String.join(", ", java.util.stream.Stream.concat(ALLOWED.stream(), COMPOUND.stream()).sorted().toList()) + ")");
            }
            commands.add(normalized);
        }
        if (commands.isEmpty()) {
            commands.add(DEFAULT);
        }
        return commands;
    }

    /** 501 {@code feature_disabled} pour un adaptateur que l'image n'a pas. */
    public static void checkAdapter(String adapter) {
        if (StringUtils.isNotBlank(adapter) && !ADAPTERS.contains(adapter.trim().toLowerCase(Locale.ROOT))) {
            throw new FeatureDisabledException("dbt-adapter/" + adapter.trim().toLowerCase(Locale.ROOT));
        }
    }

    private static final java.util.regex.Pattern PROJECT_DIR = java.util.regex.Pattern.compile("^/[A-Za-z0-9._/-]{1,255}$");

    /** Un {@code project_dir} acceptable : chemin absolu de l'image, caractères sûrs, aucun segment {@code ..}. */
    public static boolean isProjectDir(String projectDir) {
        String dir = projectDir == null ? "" : projectDir.trim();
        return PROJECT_DIR.matcher(dir).matches() && java.util.Arrays.stream(dir.split("/")).noneMatch(".."::equals);
    }
}
