package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The two drift measures (F7.5), without dependencies: PSI (population stability index) and
 * two-sample Kolmogorov-Smirnov.
 *
 * <ul>
 *   <li><strong>Numeric PSI</strong>: the bin edges are the quantiles of the REFERENCE
 *       ({@code bins} bins, duplicate edges merged), {@code PSI = Σ (c − r) · ln(c / r)} over the
 *       proportions, each proportion floored at {@value #EPSILON} so that an empty bin does not give
 *       infinity;</li>
 *   <li><strong>Categorical PSI</strong>: same terms over the categories of both windows;</li>
 *   <li><strong>KS</strong>: {@code D = sup |F_ref − F_cur|}, p-value by Kolmogorov's asymptotic
 *       distribution with the Stephens correction ({@code λ = (√n_e + 0,12 + 0,11/√n_e) · D}).</li>
 * </ul>
 * <p>Customary PSI thresholds: below 0.1 stable, below 0.25 to be watched, beyond that drift.</p>
 */
public final class DriftStatistics {

    public static final double EPSILON = 1e-4;
    public static final double WARNING = 0.1;
    public static final double DRIFT = 0.25;

    private DriftStatistics() {
    }

    public static String status(double psi) {
        return psi < WARNING ? "stable" : psi < DRIFT ? "warning" : "drift";
    }

    public static double psiNumeric(double[] reference, double[] current, int bins) {
        if (reference.length == 0 || current.length == 0) {
            return 0;
        }
        double[] sorted = reference.clone();
        Arrays.sort(sorted);
        int classes = Math.max(2, bins);
        double[] edges = new double[classes - 1];
        int unique = 0;
        for (int i = 1; i < classes; i++) {
            double q = sorted[Math.min(sorted.length - 1, (int) Math.floor((double) i * sorted.length / classes))];
            if (unique == 0 || q > edges[unique - 1]) {
                edges[unique++] = q;
            }
        }
        double[] cut = Arrays.copyOf(edges, unique);
        double[] r = proportions(reference, cut);
        double[] c = proportions(current, cut);
        return psi(r, c);
    }

    static double[] proportions(double[] values, double[] edges) {
        double[] counts = new double[edges.length + 1];
        for (double v : values) {
            int k = Arrays.binarySearch(edges, v);
            int bin = k >= 0 ? k + 1 : -k - 1;
            counts[bin]++;
        }
        for (int i = 0; i < counts.length; i++) {
            counts[i] = counts[i] / values.length;
        }
        return counts;
    }

    static double psi(double[] reference, double[] current) {
        double total = 0;
        for (int i = 0; i < reference.length; i++) {
            double r = Math.max(reference[i], EPSILON);
            double c = Math.max(current[i], EPSILON);
            total += (c - r) * Math.log(c / r);
        }
        return total;
    }

    public static double psiCategorical(List<String> reference, List<String> current) {
        if (reference.isEmpty() || current.isEmpty()) {
            return 0;
        }
        Map<String, Double> r = frequencies(reference);
        Map<String, Double> c = frequencies(current);
        Set<String> categories = new LinkedHashSet<>(r.keySet());
        categories.addAll(c.keySet());
        double[] rp = new double[categories.size()];
        double[] cp = new double[categories.size()];
        int i = 0;
        for (String category : categories) {
            rp[i] = r.getOrDefault(category, 0d);
            cp[i] = c.getOrDefault(category, 0d);
            i++;
        }
        return psi(rp, cp);
    }

    static Map<String, Double> frequencies(List<String> values) {
        Map<String, Double> out = new HashMap<>();
        for (String v : values) {
            out.merge(v, 1d, Double::sum);
        }
        out.replaceAll((k, v) -> v / values.size());
        return out;
    }

    /** The two-sample Kolmogorov-Smirnov D statistic. */
    public static double ks(double[] reference, double[] current) {
        double[] a = reference.clone();
        double[] b = current.clone();
        Arrays.sort(a);
        Arrays.sort(b);
        int i = 0;
        int j = 0;
        double d = 0;
        while (i < a.length && j < b.length) {
            double x = Math.min(a[i], b[j]);
            while (i < a.length && a[i] <= x) {
                i++;
            }
            while (j < b.length && b[j] <= x) {
                j++;
            }
            d = Math.max(d, Math.abs((double) i / a.length - (double) j / b.length));
        }
        return d;
    }

    /** The asymptotic p-value of D for sample sizes {@code n} and {@code m}. */
    public static double ksPValue(double d, int n, int m) {
        if (n == 0 || m == 0) {
            return 1;
        }
        double ne = Math.sqrt((double) n * m / (n + m));
        double lambda = (ne + 0.12 + 0.11 / ne) * d;
        if (lambda < 1e-3) {
            return 1;
        }
        double sum = 0;
        for (int k = 1; k <= 100; k++) {
            double term = 2 * Math.pow(-1, k - 1) * Math.exp(-2 * k * k * lambda * lambda);
            sum += term;
            if (Math.abs(term) < 1e-10) {
                break;
            }
        }
        return Math.max(0, Math.min(1, sum));
    }
}
