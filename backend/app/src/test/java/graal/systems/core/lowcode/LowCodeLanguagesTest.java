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
 * {@code mode} ≠ {@code LanguageType} — {@code docs/handoff/J2.md} §2ter, point 3.
 *
 * <p>Le gabarit du scheduler accepte {@code apache_beam} et {@code ray} ; le service low-code
 * connait {@code beam} et ne connait pas {@code ray} du tout. Un job low-code dans l'un de ces
 * deux modes partait donc en <strong>422</strong>, avec un message de validation pydantic sur une
 * enumeration.</p>
 */
class LowCodeLanguagesTest {

    @Test
    @DisplayName("les modes identiques des deux cotes passent tels quels")
    void identicalModesPassThrough() {
        assertThat(LowCodeLanguages.requireLanguageFor("pyspark")).isEqualTo("pyspark");
        assertThat(LowCodeLanguages.requireLanguageFor("pandas")).isEqualTo("pandas");
        assertThat(LowCodeLanguages.requireLanguageFor("dask")).isEqualTo("dask");
        assertThat(LowCodeLanguages.requireLanguageFor("flink")).isEqualTo("flink");
        assertThat(LowCodeLanguages.requireLanguageFor("java")).isEqualTo("java");
    }

    @Test
    @DisplayName("apache_beam est traduit en beam : c'est le seul vrai renommage")
    void apacheBeamIsTranslated() {
        assertThat(LowCodeLanguages.requireLanguageFor("apache_beam")).isEqualTo("beam");
        assertThat(LowCodeLanguages.requireLanguageFor("beam")).isEqualTo("beam");
    }

    @Test
    @DisplayName("ray est refuse ICI, et l'erreur nomme le champ fautif")
    void rayIsRefusedEarly() {
        assertThat(LowCodeLanguages.languageFor("ray")).isEmpty();

        assertThatThrownBy(() -> LowCodeLanguages.requireLanguageFor("ray"))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    InternalException exception = (InternalException) e;
                    assertThat(exception.getError().getCode()).isEqualTo("WRONG_TYPE_PARAMETER");
                    assertThat(exception.getError().getMessage()).contains("ray").contains("pyspark");
                    // Arbitrage 1 du contrat : l'erreur designe le champ, le front n'a plus a le
                    // deviner dans le texte du message.
                    assertThat(exception.getError().getErrors()).hasSize(1);
                    assertThat(exception.getError().getErrors().get(0).getField()).isEqualTo("mode");
                });
    }

    @Test
    @DisplayName("un mode vide, nul ou inconnu est refuse de la meme facon")
    void unknownModesAreRefused() {
        for (String mode : new String[]{null, "", "  ", "spark", "PySpark3"}) {
            assertThat(LowCodeLanguages.languageFor(mode)).as("mode %s", mode).isEmpty();
        }
    }

    @Test
    @DisplayName("la casse et les espaces ne changent rien")
    void theLookupIsLenientOnCaseAndSpaces() {
        assertThat(LowCodeLanguages.requireLanguageFor(" APACHE_BEAM ")).isEqualTo("beam");
    }

    @Test
    @DisplayName("tous les modes annonces sont effectivement traduisibles")
    void everyAdvertisedModeIsTranslatable() {
        assertThat(LowCodeLanguages.SUPPORTED_MODES)
                .isNotEmpty()
                .allSatisfy(mode -> assertThat(LowCodeLanguages.languageFor(mode)).isPresent());
        assertThat(LowCodeLanguages.SUPPORTED_MODES).doesNotContain("ray");
    }

    @Test
    @DisplayName("les six modes se lancent depuis le lot L04 (dette 54 fermée) ; un mode inconnu reste un 400 nommé")
    void everyModeLaunches() {
        for (String mode : new String[]{"pyspark", "pandas", "dask", " PySpark ", "java", "flink", "beam", "apache_beam"}) {
            LowCodeLanguages.requireRunnable(mode);
        }
        assertThatThrownBy(() -> LowCodeLanguages.requireRunnable("ray")).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("polars et duckdb se génèrent ET se lancent (image polars-duckdb) depuis le 2026-10-27")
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
