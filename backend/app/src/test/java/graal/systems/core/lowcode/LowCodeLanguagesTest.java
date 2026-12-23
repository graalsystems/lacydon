package graal.systems.core.lowcode;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code mode} ≠ {@code LanguageType} — {@code docs/handoff/J2.md} §2ter, item 3.
 *
 * <p>The scheduler template accepts {@code apache_beam} and {@code ray}; the low-code service
 * knows {@code beam} and does not know {@code ray} at all. A low-code job in either of these
 * two modes therefore failed with <strong>422</strong>, with a pydantic validation message about an
 * enumeration.</p>
 */
class LowCodeLanguagesTest {

    @Test
    @DisplayName("the modes identical on both sides pass as is")
    void identicalModesPassThrough() {
        assertThat(LowCodeLanguages.requireLanguageFor("pyspark")).isEqualTo("pyspark");
        assertThat(LowCodeLanguages.requireLanguageFor("pandas")).isEqualTo("pandas");
        assertThat(LowCodeLanguages.requireLanguageFor("dask")).isEqualTo("dask");
        assertThat(LowCodeLanguages.requireLanguageFor("flink")).isEqualTo("flink");
        assertThat(LowCodeLanguages.requireLanguageFor("java")).isEqualTo("java");
    }

    @Test
    @DisplayName("apache_beam is translated to beam: it is the only real renaming")
    void apacheBeamIsTranslated() {
        assertThat(LowCodeLanguages.requireLanguageFor("apache_beam")).isEqualTo("beam");
        assertThat(LowCodeLanguages.requireLanguageFor("beam")).isEqualTo("beam");
    }

    @Test
    @DisplayName("ray is refused HERE, and the error names the faulty field")
    void rayIsRefusedEarly() {
        assertThat(LowCodeLanguages.languageFor("ray")).isEmpty();

        assertThatThrownBy(() -> LowCodeLanguages.requireLanguageFor("ray"))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    InternalException exception = (InternalException) e;
                    assertThat(exception.getError().getCode()).isEqualTo("WRONG_TYPE_PARAMETER");
                    assertThat(exception.getError().getMessage()).contains("ray").contains("pyspark");
                    // Contract decision 1: the error designates the field, the front end no longer has to
                    // guess it from the message text.
                    assertThat(exception.getError().getErrors()).hasSize(1);
                    assertThat(exception.getError().getErrors().get(0).getField()).isEqualTo("mode");
                });
    }

    @Test
    @DisplayName("an empty, null or unknown mode is refused the same way")
    void unknownModesAreRefused() {
        for (String mode : new String[]{null, "", "  ", "spark", "PySpark3"}) {
            assertThat(LowCodeLanguages.languageFor(mode)).as("mode %s", mode).isEmpty();
        }
    }

    @Test
    @DisplayName("case and spaces change nothing")
    void theLookupIsLenientOnCaseAndSpaces() {
        assertThat(LowCodeLanguages.requireLanguageFor(" APACHE_BEAM ")).isEqualTo("beam");
    }

    @Test
    @DisplayName("all the announced modes can actually be translated")
    void everyAdvertisedModeIsTranslatable() {
        assertThat(LowCodeLanguages.SUPPORTED_MODES)
                .isNotEmpty()
                .allSatisfy(mode -> assertThat(LowCodeLanguages.languageFor(mode)).isPresent());
        assertThat(LowCodeLanguages.SUPPORTED_MODES).doesNotContain("ray");
    }

    @Test
    @DisplayName("the six modes can be launched since lot L04 (debt 54 closed); an unknown mode remains an explicit 400")
    void everyModeLaunches() {
        for (String mode : new String[]{"pyspark", "pandas", "dask", " PySpark ", "java", "flink", "beam", "apache_beam"}) {
            LowCodeLanguages.requireRunnable(mode);
        }
        assertThatThrownBy(() -> LowCodeLanguages.requireRunnable("ray")).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("polars and duckdb are generated AND launched (polars-duckdb image) since 2026-10-27")
    void exportModesAreRunnable() {
        assertThat(LowCodeLanguages.requireLanguageFor("polars")).isEqualTo("polars");
        assertThat(LowCodeLanguages.requireLanguageFor(" DuckDB ")).isEqualTo("duckdb");
        assertThat(LowCodeLanguages.SUPPORTED_MODES).contains("polars", "duckdb");
        assertThat(LowCodeLanguages.RUNNABLE_MODES).contains("polars", "duckdb");
        for (String mode : new String[]{"polars", "duckdb", " POLARS "}) {
            LowCodeLanguages.requireRunnable(mode);
        }
    }
}
