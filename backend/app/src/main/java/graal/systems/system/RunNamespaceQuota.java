package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Le plafond CPU du namespace des runs ({@code graal.run.namespace}), lu sur son ResourceQuota (ADR 0089, chantier 5 :
 * l'unité de l'abonnement est le vCPU de ce quota).
 *
 * @param namespace le namespace lu
 * @param status    {@link #OK}, ou la raison pour laquelle {@code hardVcpu} est inconnu
 * @param key       la clé du quota qui borne : {@code limits.cpu}, {@code requests.cpu} ou {@code cpu}
 * @param hardVcpu  le plafond, en vCPU (le plus petit des plafonds CPU des ResourceQuota du namespace) ; {@code null}
 *                  si inconnu
 * @param usedVcpu  ce que le quota compte comme alloué MAINTENANT pour la même clé ; {@code null} si inconnu
 */
public record RunNamespaceQuota(String namespace, String status, String key, Double hardVcpu, Double usedVcpu) {

    /** Plafond lu. */
    public static final String OK = "ok";
    /** graal-api n'a pas le droit de lire les ResourceQuota du namespace (403) : un geste d'infrastructure. */
    public static final String FORBIDDEN = "forbidden";
    /** Le namespace n'a aucun ResourceQuota qui borne le CPU. */
    public static final String ABSENT = "absent";
    /** Aucune infrastructure Kubernetes de la plateforme ne vise ce namespace. */
    public static final String NO_INFRASTRUCTURE = "no_infrastructure";
    /** Lecture impossible pour une autre raison (cluster injoignable…), journalisée. */
    public static final String ERROR = "error";

    public static RunNamespaceQuota unknown(String namespace, String status) {
        return new RunNamespaceQuota(namespace, status, null, null, null);
    }
}
