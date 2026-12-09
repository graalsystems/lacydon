package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Le plafond CPU du namespace des runs, lu sur son ResourceQuota (ADR 0089, décision 4 : l'unité de l'abonnement est le
 * vCPU de ce quota). {@code status} vaut {@code ok} quand {@code hardVcpu} est connu, sinon la raison :
 * {@code forbidden} (graal-api n'a pas le droit de lire les ResourceQuota — geste d'infrastructure), {@code absent}
 * (aucun ResourceQuota CPU), {@code no_infrastructure}, {@code error}, {@code unavailable} (lecteur coupé).
 */
public record RunQuota(String namespace, String status, String key, Double hardVcpu, Double usedVcpu) {

    public static final String OK = "ok";
    public static final String UNAVAILABLE = "unavailable";

    public static RunQuota unavailable() {
        return new RunQuota(null, UNAVAILABLE, null, null, null);
    }
}
