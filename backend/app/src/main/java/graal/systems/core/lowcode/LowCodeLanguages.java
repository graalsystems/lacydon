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
 * The mapping table between the <strong>{@code mode}</strong> of a low-code job and the
 * <strong>{@code LanguageType}</strong> of the low-code service.
 *
 * <h2>The problem it solves</h2>
 * <p>Two lists played the same role without ever having been aligned
 * ({@code docs/handoff/J2.md} §2ter, point 3):</p>
 * <table border="1">
 *   <caption>The two lists</caption>
 *   <tr><th>{@code mode} — scheduler template</th><th>{@code LanguageType} — low-code service</th></tr>
 *   <tr><td>{@code pyspark}, {@code pandas}, {@code flink}, {@code dask}</td><td>identical</td></tr>
 *   <tr><td>{@code apache_beam}</td><td>is called {@code beam}</td></tr>
 *   <tr><td>{@code ray}</td><td><strong>does not exist</strong></td></tr>
 *   <tr><td>—</td><td>{@code java}, without a matching {@code mode}</td></tr>
 * </table>
 *
 * <p>Consequence before this fix: a low-code job in {@code apache_beam} or in {@code ray}
 * was sent to the low-code service and came back as a <strong>422</strong>, with a pydantic validation
 * message about an enumeration — incomprehensible to someone who filled in a form in
 * the console.</p>
 *
 * <h2>What is decided</h2>
 * <ul>
 *   <li><strong>{@code apache_beam} → {@code beam}</strong>: it is a renaming, the table carries
 *       it. Neither side has to change its vocabulary.</li>
 *   <li><strong>{@code ray} is refused here</strong>, at the entrance, with a message that names the faulty
 *       field ({@code mode}) and lists the possible values. The scheduler can launch Ray —
 *       it has a {@code RayOptions} — but low-code cannot <em>generate</em> its code. A
 *       low-code job in {@code ray} therefore makes no sense, and saying so early costs one HTTP request
 *       less and one readable message more.</li>
 * </ul>
 */
public final class LowCodeLanguages {

    /** Low-code job {@code mode} → low-code service {@code LanguageType}. */
    private static final Map<String, String> MODE_TO_LANGUAGE;

    static {
        Map<String, String> table = new LinkedHashMap<>();
        table.put("pyspark", "pyspark");
        table.put("pandas", "pandas");
        table.put("flink", "flink");
        table.put("dask", "dask");
        table.put("java", "java");
        table.put("beam", "beam");
        // The only real renaming: the scheduler template says apache_beam, low-code says beam.
        table.put("apache_beam", "beam");
        // Exports of 2026-10-27: generated and verified by the engine (POST /code?download, POST /tasks/actions),
        // executed in the polars-duckdb image (RUNNABLE_MODES).
        table.put("polars", "polars");
        table.put("duckdb", "duckdb");
        MODE_TO_LANGUAGE = Map.copyOf(table);
    }

    /** The accepted {@code mode}s, in the order they are offered to the user. */
    public static final List<String> SUPPORTED_MODES =
            List.of("pyspark", "pandas", "dask", "flink", "beam", "apache_beam", "java", "polars", "duckdb");

    /**
     * The modes that a RUN can execute. Since lot L04 (2026-10-10), all six: debt 54 (501
     * {@code lowcode-mode/<mode>} for {@code java}, {@code flink}, {@code beam}) is closed.
     * <ul>
     *   <li>{@code java}: {@code SparkPipeline.java} compiled by the javac of the {@code spark} image
     *       ({@code low-code-build} init container, against {@code /opt/spark/jars}), then {@code spark-submit
     *       --class SparkPipeline} in local mode;</li>
     *   <li>{@code flink}: the jars of the {@code flink} image copied by an init container, {@code
     *   FlinkPipeline.java}
     *       compiled against them by the same javac, then {@code flink run} (local);</li>
     *   <li>{@code beam} / {@code apache_beam}: {@code src/code.py} (Beam Python) in the
     *       {@code beam-python} image, DirectRunner.</li>
     * </ul>
     * No Maven resolution or network in the pod: {@code pom.xml} is not read, the classes come from the
     * images. A Flink DAG that uses a connector absent from the {@code flink} image (Parquet, JDBC) fails
     * at compilation, naming it.
     *
     * <p>{@code polars} and {@code duckdb} (2026-10-27): {@code src/code.py} (Polars, or the frozen launcher that
     * runs {@code pipeline.sql}) on the path of python jobs, in the {@code polars-duckdb} image
     * ({@code graal.runtime.images.polars-duckdb}, httpfs preinstalled). Image not configured: 501
     * {@code runtime-image/polars-duckdb} at launch, by {@code RuntimeImageResolver}.</p>
     */
    public static final List<String> RUNNABLE_MODES =
            List.of("pyspark", "pandas", "dask", "java", "flink", "beam", "apache_beam", "polars", "duckdb");

    private LowCodeLanguages() {
    }

    /**
     * Nothing if a run can execute this mode; explicit 400 if the mode is unknown ({@link #requireLanguageFor});
     * 501 {@code feature_disabled} ({@code lowcode-mode/<mode>}) if the code can be generated but not launched.
     */
    public static void requireRunnable(String mode) {
        requireLanguageFor(mode);
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        if (!RUNNABLE_MODES.contains(normalized)) {
            throw new FeatureDisabledException("lowcode-mode/" + normalized);
        }
    }

    /**
     * The {@code LanguageType} matching this {@code mode}, or empty if low-code cannot
     * generate this language.
     */
    public static Optional<String> languageFor(String mode) {
        if (mode == null || mode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(MODE_TO_LANGUAGE.get(mode.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * Like {@link #languageFor(String)}, but throws an error that <strong>names the field</strong>
     * rather than letting a 422 come back from the low-code service.
     *
     * @throws graal.systems.core.InternalException {@code WRONG_TYPE_PARAMETER} on {@code mode}
     */
    public static String requireLanguageFor(String mode) {
        return languageFor(mode).orElseThrow(() ->
                SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                        "mode", String.join(", ", SUPPORTED_MODES), String.valueOf(mode)));
    }
}
