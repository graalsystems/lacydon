package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;
import graal.systems.billing.MeasureRequest;
import graal.systems.billing.Measured;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le taux d'utilisation d'un projet : ce que ses charges ont CONSOMMÉ (relevé des pods, ADR 0053) divisé par ce qu'elles
 * ont RÉSERVÉ (usages {@code INSTANCE}, l'unité facturée, ADR 0089 décision 2). Calcul pur, testé par
 * {@code ResourceUtilizationTest}.
 *
 * <h2>Rattachement : charge par charge, pas fenêtre contre fenêtre</h2>
 * <p>Une ligne d'usage est datée de la FIN de ce qu'elle facture (fin du run ; fin de la période d'un espace ou d'un
 * endpoint, clôturée à l'arrêt et à chaque changement de mois). Comparer « l'alloué daté dans la fenêtre » au « mesuré
 * dans la fenêtre » mélangerait des choses différentes : un espace qui tourne depuis le 1er est mesuré mais pas encore
 * alloué (taux &gt; 100 %), un run commencé avant la fenêtre est alloué en entier mais mesuré en partie. Chaque ligne est
 * donc mise en regard de la mesure de SA charge :</p>
 * <ul>
 *   <li>une ligne qui porte {@code run_id} : la consommation du run sur toute sa vie (le relevé porte le label
 *       {@code run_id} ; plusieurs lignes d'un même run — plusieurs types d'instance — partagent sa mesure) ;</li>
 *   <li>{@code endpoint_id} ou {@code workspace_id} : la consommation de l'endpoint ou de l'espace sur
 *       {@code [fin − durée, fin[}, la période que la ligne facture ;</li>
 *   <li>une autre ligne (flux, entrepôt géré, usage posé à la main) : allouée, jamais mesurée — le relevé ne connaît
 *       que les runs, espaces et endpoints.</li>
 * </ul>
 *
 * <h2>Ce qui est rendu, par projet</h2>
 * <ul>
 *   <li><strong>alloué</strong> : vCPU × heures (et Gio × heures) de TOUTES les lignes du projet dont le type d'instance
 *       est au catalogue — le même usage que le montant ;</li>
 *   <li><strong>utilisé</strong> : la consommation mesurée des charges qui ont au moins un relevé ; absent si aucune ;</li>
 *   <li><strong>taux</strong> : utilisé ÷ alloué DE CES MÊMES CHARGES (jamais ÷ l'alloué total : une charge sans relevé
 *       n'est pas une charge à 0 %) ; absent si rien n'est mesuré ;</li>
 *   <li><strong>couverture</strong> : la part des vCPU × heures alloués qui a une mesure. Un taux sur 10 % de l'alloué
 *       se lit autrement qu'un taux sur 100 %.</li>
 * </ul>
 *
 * <p>Une ligne dont le type d'instance n'est plus au catalogue n'entre nulle part : sa taille est inconnue, on ne
 * l'invente pas (l'ordonnanceur, lui, prend 1 vCPU / 1 Gio par défaut — {@code RunFootprint}).</p>
 */
final class ResourceUtilization {

    private ResourceUtilization() {
    }

    /** Le taux d'un projet ; chaque champ {@code null} = inconnu. */
    record Utilization(BigDecimal cpuAllocatedCoreHours, BigDecimal cpuUsedCoreHours, BigDecimal cpuUtilization,
                       BigDecimal memoryAllocatedGbHours, BigDecimal memoryUsedGbHours, BigDecimal memoryUtilization,
                       BigDecimal coverage) {
    }

    /** L'alloué d'une charge (somme de ses lignes) et le projet qui la porte. */
    private static final class Allocation {
        final String projectId;
        double cpu;
        double memory;

        Allocation(String projectId) {
            this.projectId = projectId;
        }
    }

    /** Le plan d'un calcul : les mesures à demander, puis {@link #result} quand elles sont là. */
    static final class Plan {
        private final Map<MeasureRequest, Allocation> measurable = new LinkedHashMap<>();
        /** L'alloué de TOUTES les lignes dimensionnées, par projet ({@code null} = sans projet). */
        private final Map<String, double[]> allocated = new HashMap<>();

        List<MeasureRequest> requests() {
            return new ArrayList<>(this.measurable.keySet());
        }

        /** Le taux de chaque projet ({@code null} = l'usage sans projet), mesures dans l'ordre de {@link #requests}. */
        Map<String, Utilization> result(List<Measured> measured) {
            Map<String, double[]> used = new HashMap<>(); // cpu alloué mesuré, cpu utilisé, mem allouée mesurée, mem utilisée
            int i = 0;
            for (Allocation allocation : this.measurable.values()) {
                Measured m = measured != null && i < measured.size() ? measured.get(i) : Measured.NONE;
                i++;
                if (m == null || !m.measured()) {
                    continue;
                }
                double[] u = used.computeIfAbsent(allocation.projectId, k -> new double[4]);
                u[0] += allocation.cpu;
                u[1] += m.cpuCoreHours();
                u[2] += allocation.memory;
                u[3] += m.memoryGibHours();
            }
            Map<String, Utilization> result = new HashMap<>();
            this.allocated.forEach((project, a) -> {
                double[] u = used.get(project);
                boolean any = u != null;
                result.put(project, new Utilization(
                        hours(a[0]),
                        any ? hours(u[1]) : null,
                        any ? ratio(u[1], u[0]) : null,
                        hours(a[1]),
                        any ? hours(u[3]) : null,
                        any ? ratio(u[3], u[2]) : null,
                        any ? ratio(u[0], a[0]) : (a[0] > 0 ? BigDecimal.ZERO.setScale(4) : null)));
            });
            return result;
        }
    }

    /** Ce qu'il faut mesurer pour ces lignes, et l'alloué de chaque projet. */
    static Plan plan(List<InstanceUsageLine> lines, Map<String, InstanceSize> sizes) {
        Plan plan = new Plan();
        for (InstanceUsageLine line : lines) {
            InstanceSize size = line.instanceType() == null ? null : sizes.get(line.instanceType());
            if (size == null || line.quantity() <= 0) {
                continue;
            }
            double cpu = size.vcpus() * line.quantity() / 60d;
            double memory = size.memoryGib() * line.quantity() / 60d;
            double[] a = plan.allocated.computeIfAbsent(line.projectId(), k -> new double[2]);
            a[0] += cpu;
            a[1] += memory;
            MeasureRequest request = requestFor(line);
            if (request != null) {
                Allocation allocation = plan.measurable.computeIfAbsent(request, k -> new Allocation(line.projectId()));
                allocation.cpu += cpu;
                allocation.memory += memory;
            }
        }
        return plan;
    }

    /** La mesure qui répond à cette ligne, ou {@code null} si le relevé ne connaît pas sa charge. */
    static MeasureRequest requestFor(InstanceUsageLine line) {
        if (notBlank(line.runId())) {
            return new MeasureRequest(MeasureRequest.RUN, line.runId(), null, null);
        }
        String kind = notBlank(line.endpointId()) ? MeasureRequest.ENDPOINT : notBlank(line.workspaceId()) ? MeasureRequest.WORKSPACE : null;
        if (kind == null || line.created() == null) {
            return null;
        }
        // UsagePeriods date la ligne de la fin de sa période − 1 ms ; la durée est quantity ÷ instances minutes.
        java.time.Instant end = line.created().plusMillis(1);
        java.time.Instant start = end.minus(Duration.ofSeconds(Math.round(line.minutes() * 60d)));
        return new MeasureRequest(kind, MeasureRequest.ENDPOINT.equals(kind) ? line.endpointId() : line.workspaceId(), start, end);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    static BigDecimal hours(double value) {
        return BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP);
    }

    static BigDecimal ratio(double numerator, double denominator) {
        if (denominator <= 0) {
            return null;
        }
        return BigDecimal.valueOf(numerator / denominator).setScale(4, RoundingMode.HALF_UP);
    }
}
