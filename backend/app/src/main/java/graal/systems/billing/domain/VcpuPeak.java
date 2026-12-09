package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Le pic des vCPU ALLOUÉS sur une fenêtre, tous locataires confondus (ADR 0089, page « Abonnement »). Calcul pur, testé
 * par {@code VcpuPeakTest}.
 *
 * <h2>Source : les usages {@code INSTANCE}</h2>
 * <p>Chaque ligne dit qu'un type d'instance a été réservé {@code quantity ÷ instances} minutes, {@code instances} fois,
 * jusqu'à sa date ({@code RunUsage} : du démarrage effectif à la fin du run ; {@code UsagePeriods} : la période d'un
 * espace ou d'un endpoint, close à l'arrêt et à chaque changement de mois). Elle devient un intervalle
 * {@code [date − durée, date]} de {@code vCPU du type × instances} ; le pic est le maximum de la somme des intervalles
 * ouverts (balayage, une fin passe avant un début au même instant), borné à la fenêtre.</p>
 *
 * <p>Pourquoi pas le relevé des pods (ADR 0053) : il mesure ce que les pods CONSOMMENT, pas ce qu'ils réservent — or
 * l'abonnement porte sur l'alloué (décision 2). Pourquoi pas le ResourceQuota : il ne connaît que l'instant présent. Il
 * complète le calcul pour ce que les usages ne disent pas encore (voir {@code SubscriptionUsageManager}).</p>
 *
 * <p>Limites : une charge en cours n'a pas encore de ligne (un run l'écrit à sa fin, un espace à son arrêt ou au
 * changement de mois) ; les pods en attente (Pending, tirage d'image) ne sont pas comptés, le quota les compte ; un
 * usage ne dit pas sur quelle infrastructure il a tourné (un run sur un autre cluster du client est compté) ; un type
 * d'instance retiré du catalogue n'a plus de taille (rendu à part, jamais estimé).</p>
 */
final class VcpuPeak {

    private VcpuPeak() {
    }

    /**
     * @param vcpus le pic ; 0 si rien n'a été alloué dans la fenêtre ; {@code null} si des usages existent mais qu'aucun
     *              n'a de taille connue (inconnu, pas zéro)
     */
    record Result(Double vcpus, Instant at, List<String> unsizedInstanceTypes) {
    }

    private record Edge(Instant at, double delta) {
    }

    static Result compute(List<InstanceUsageLine> lines, Map<String, InstanceSize> sizes, Instant from, Instant to) {
        List<Edge> edges = new ArrayList<>();
        TreeSet<String> unsized = new TreeSet<>();
        for (InstanceUsageLine line : lines) {
            if (line.created() == null || line.quantity() <= 0) {
                continue;
            }
            InstanceSize size = line.instanceType() == null ? null : sizes.get(line.instanceType());
            if (size == null) {
                if (line.instanceType() != null) {
                    unsized.add(line.instanceType());
                }
                continue;
            }
            Instant end = line.created();
            Instant start = end.minus(Duration.ofSeconds(Math.round(line.minutes() * 60d)));
            Instant clippedStart = start.isBefore(from) ? from : start;
            Instant clippedEnd = end.isAfter(to) ? to : end;
            if (!clippedEnd.isAfter(clippedStart)) {
                continue;
            }
            double vcpus = size.vcpus() * Math.max(1, line.instances());
            edges.add(new Edge(clippedStart, vcpus));
            edges.add(new Edge(clippedEnd, -vcpus));
        }
        // Au même instant, les fins avant les débuts : deux charges qui se succèdent ne se cumulent pas.
        edges.sort(Comparator.comparing(Edge::at).thenComparingDouble(Edge::delta));
        double current = 0;
        double peak = 0;
        Instant at = null;
        for (Edge edge : edges) {
            current += edge.delta();
            if (current > peak + 1e-9) {
                peak = current;
                at = edge.at();
            }
        }
        if (edges.isEmpty() && !unsized.isEmpty()) {
            return new Result(null, null, List.copyOf(unsized));
        }
        return new Result(peak, at, List.copyOf(unsized));
    }
}
