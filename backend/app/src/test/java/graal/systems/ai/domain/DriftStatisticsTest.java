package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class DriftStatisticsTest {

    static double[] normal(Random random, int n, double mean) {
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = mean + random.nextGaussian();
        }
        return out;
    }

    @Test
    @DisplayName("same distribution: low PSI, small KS, high p-value; distribution shifted by one standard deviation: clear drift")
    void numericDrift() {
        Random random = new Random(42);
        double[] reference = normal(random, 2000, 0);
        double[] same = normal(random, 2000, 0);
        double[] shifted = normal(random, 2000, 1);
        double psiSame = DriftStatistics.psiNumeric(reference, same, 10);
        double psiShifted = DriftStatistics.psiNumeric(reference, shifted, 10);
        assertThat(psiSame).isLessThan(DriftStatistics.WARNING);
        assertThat(psiShifted).isGreaterThan(DriftStatistics.DRIFT);
        assertThat(DriftStatistics.status(psiShifted)).isEqualTo("drift");
        double dSame = DriftStatistics.ks(reference, same);
        double dShifted = DriftStatistics.ks(reference, shifted);
        assertThat(dSame).isLessThan(0.06);
        assertThat(dShifted).isCloseTo(0.38, within(0.05));
        assertThat(DriftStatistics.ksPValue(dSame, 2000, 2000)).isGreaterThan(0.01);
        assertThat(DriftStatistics.ksPValue(dShifted, 2000, 2000)).isLessThan(1e-6);
    }

    @Test
    @DisplayName("exact KS on a small case, and categorical PSI")
    void smallCasesAndCategories() {
        assertThat(DriftStatistics.ks(new double[]{1, 2, 3, 4}, new double[]{3, 4, 5, 6})).isCloseTo(0.5, within(1e-9));
        List<String> reference = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            reference.add(i < 50 ? "nord" : "sud");
            current.add(i < 90 ? "nord" : "sud");
        }
        assertThat(DriftStatistics.psiCategorical(reference, reference)).isZero();
        assertThat(DriftStatistics.psiCategorical(reference, current)).isGreaterThan(DriftStatistics.DRIFT);
        List<String> withNew = new ArrayList<>(reference);
        withNew.set(0, "est");
        assertThat(DriftStatistics.psiCategorical(reference, withNew)).as("a new category counts, without infinity").isFinite().isPositive();
    }
}
