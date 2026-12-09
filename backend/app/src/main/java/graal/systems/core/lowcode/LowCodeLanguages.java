package graal.systems.core.lowcode;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * La table de correspondance entre le <strong>{@code mode}</strong> d'un job low-code et le
 * <strong>{@code LanguageType}</strong> du service low-code.
 *
 * <h2>Le probleme qu'elle resout</h2>
 * <p>Deux listes portaient le meme role sans jamais avoir ete alignees
 * ({@code docs/handoff/J2.md} §2ter, point 3) :</p>
 * <table border="1">
 *   <caption>Les deux listes</caption>
 *   <tr><th>{@code mode} — gabarit du scheduler</th><th>{@code LanguageType} — service low-code</th></tr>
 *   <tr><td>{@code pyspark}, {@code pandas}, {@code flink}, {@code dask}</td><td>identiques</td></tr>
 *   <tr><td>{@code apache_beam}</td><td>s'appelle {@code beam}</td></tr>
 *   <tr><td>{@code ray}</td><td><strong>n'existe pas</strong></td></tr>
 *   <tr><td>—</td><td>{@code java}, sans {@code mode} correspondant</td></tr>
 * </table>
 *
 * <p>Consequence avant ce correctif : un job low-code en {@code apache_beam} ou en {@code ray}
 * partait vers le service low-code et revenait en <strong>422</strong>, avec un message de
 * validation pydantic sur une enumeration — incomprehensible pour qui a rempli un formulaire dans
 * la console.</p>
 *
 * <h2>Ce qui est tranche</h2>
 * <ul>
 *   <li><strong>{@code apache_beam} → {@code beam}</strong> : c'est un renommage, la table le
 *       porte. Aucun des deux cotes n'a a changer de vocabulaire.</li>
 *   <li><strong>{@code ray} est refuse ici</strong>, a l'entree, avec un message qui nomme le champ
 *       fautif ({@code mode}) et enumere les valeurs possibles. Le scheduler sait lancer du Ray —
 *       il a un {@code RayOptions} — mais le low-code ne sait pas en <em>generer</em> le code. Un
 *       job low-code en {@code ray} n'a donc pas de sens, et le dire tot coute une requete HTTP de
 *       moins et un message lisible de plus.</li>
 * </ul>
 */
public final class LowCodeLanguages {

    /** {@code mode} du job low-code → {@code LanguageType} du service low-code. */
    private static final Map<String, String> MODE_TO_LANGUAGE;

    static {
        Map<String, String> table = new LinkedHashMap<>();
        table.put("pyspark", "pyspark");
        table.put("pandas", "pandas");
        table.put("flink", "flink");
        table.put("dask", "dask");
        table.put("java", "java");
        table.put("beam", "beam");
        // Le seul vrai renommage : le gabarit du scheduler dit apache_beam, le low-code dit beam.
        table.put("apache_beam", "beam");
        // Exports du 2026-10-27 : generes et verifies par le moteur (POST /code?download, POST /tasks/actions),
        // executes dans l'image polars-duckdb (RUNNABLE_MODES).
        table.put("polars", "polars");
        table.put("duckdb", "duckdb");
        MODE_TO_LANGUAGE = Map.copyOf(table);
    }

    /** Les {@code mode} acceptes, dans l'ordre ou on les propose a l'utilisateur. */
    public static final List<String> SUPPORTED_MODES =
            List.of("pyspark", "pandas", "dask", "flink", "beam", "apache_beam", "java", "polars", "duckdb");

    /**
     * Les modes qu'un RUN sait exécuter. Depuis le lot L04 (2026-10-10), les six : la dette 54 (501
     * {@code lowcode-mode/<mode>} pour {@code java}, {@code flink}, {@code beam}) est fermée.
     * <ul>
     *   <li>{@code java} : {@code SparkPipeline.java} compilé par le javac de l'image {@code spark}
     *       (init-container {@code low-code-build}, contre {@code /opt/spark/jars}), puis {@code spark-submit
     *       --class SparkPipeline} en mode local ;</li>
     *   <li>{@code flink} : les jars de l'image {@code flink} copiés par un init-container, {@code FlinkPipeline.java}
     *       compilé contre eux par le même javac, puis {@code flink run} (local) ;</li>
     *   <li>{@code beam} / {@code apache_beam} : {@code src/code.py} (Beam Python) dans l'image
     *       {@code beam-python}, DirectRunner.</li>
     * </ul>
     * Aucune résolution Maven ni réseau dans le pod : {@code pom.xml} n'est pas lu, les classes viennent des
     * images. Un DAG Flink qui utilise un connecteur absent de l'image {@code flink} (Parquet, JDBC) échoue
     * à la compilation, en le nommant.
     *
     * <p>{@code polars} et {@code duckdb} (2026-10-27) : {@code src/code.py} (Polars, ou le lanceur figé qui
     * exécute {@code pipeline.sql}) sur le chemin des jobs python, dans l'image {@code polars-duckdb}
     * ({@code graal.runtime.images.polars-duckdb}, httpfs préinstallée). Image non configurée : 501
     * {@code runtime-image/polars-duckdb} au lancement, par {@code RuntimeImageResolver}.</p>
     */
    public static final List<String> RUNNABLE_MODES =
            List.of("pyspark", "pandas", "dask", "java", "flink", "beam", "apache_beam", "polars", "duckdb");

    private LowCodeLanguages() {
    }

    /**
     * Rien si un run sait exécuter ce mode ; 400 nommé si le mode est inconnu ({@link #requireLanguageFor}) ;
     * 501 {@code feature_disabled} ({@code lowcode-mode/<mode>}) si le code se génère mais ne se lance pas.
     */
    public static void requireRunnable(String mode) {
        requireLanguageFor(mode);
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        if (!RUNNABLE_MODES.contains(normalized)) {
            throw new FeatureDisabledException("lowcode-mode/" + normalized);
        }
    }

    /**
     * Le {@code LanguageType} correspondant a ce {@code mode}, ou vide si le low-code ne sait pas
     * generer ce langage.
     */
    public static Optional<String> languageFor(String mode) {
        if (mode == null || mode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(MODE_TO_LANGUAGE.get(mode.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * Comme {@link #languageFor(String)}, mais leve une erreur qui <strong>nomme le champ</strong>
     * plutot que de laisser partir un 422 du service low-code.
     *
     * @throws graal.systems.core.InternalException {@code WRONG_TYPE_PARAMETER} sur {@code mode}
     */
    public static String requireLanguageFor(String mode) {
        return languageFor(mode).orElseThrow(() ->
                SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "mode", String.join(", ", SUPPORTED_MODES), String.valueOf(mode)));
    }
}
