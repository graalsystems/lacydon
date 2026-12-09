package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Ce que le kubeconfig d'une infrastructure permet à graal dans son namespace d'exécution
 * ({@code POST /infrastructures/{infrastructureId}/check}, 2026-10-23).
 *
 * <p>Chaque droit est demandé à l'apiserver par une {@code SelfSubjectAccessReview} dans le namespace
 * effectif ; le ServiceAccount des pods des runs ({@code graal.run.service-account}) est cherché par un
 * vrai {@code GET}. {@code ready} = tous les droits {@code required} sont accordés.</p>
 *
 * @param namespace le namespace effectif (celui de la cible, sinon {@code graal.run.namespace})
 * @param server    l'adresse de l'apiserver joint
 * @param checks    un résultat par (verbe, ressource)
 * @param ready     vrai si tous les droits requis sont accordés
 */
public record InfrastructureCheck(String namespace, String server, List<Check> checks, boolean ready) {

    /**
     * Un droit vérifié.
     *
     * @param verb     le verbe Kubernetes ({@code create}, {@code get}…)
     * @param resource la ressource, sous-ressource comprise ({@code pods/log})
     * @param group    le groupe d'API ({@code ""} pour le groupe de base)
     * @param allowed  accordé par l'apiserver (ou, pour le ServiceAccount, trouvé)
     * @param required exigé pour {@code ready} ; sinon indicatif (espaces de travail, capacité)
     * @param name     le nom de l'objet visé, pour le seul ServiceAccount (absent sinon)
     * @param reason   la raison d'un refus quand l'apiserver en donne une, ou « absent » (absente sinon)
     */
    public record Check(String verb, String resource, String group, boolean allowed, boolean required,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) String name,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) String reason) {
    }

    public InfrastructureCheck {
        checks = checks == null ? List.of() : List.copyOf(checks);
    }

    /** Les droits requis refusés, sous la forme {@code verbe ressource[.groupe]} : le texte du 400. */
    public List<String> missing() {
        return this.checks.stream()
                .filter(c -> c.required() && !c.allowed())
                .map(c -> c.verb() + " " + c.resource() + (c.group() == null || c.group().isEmpty() ? "" : "." + c.group())
                        + (c.name() == null ? "" : " " + c.name()) + (c.reason() == null ? "" : " (" + c.reason() + ")"))
                .toList();
    }

    /** Vrai si tous les droits requis sont accordés. */
    public static boolean allRequiredAllowed(List<Check> checks) {
        return checks.stream().filter(Check::required).allMatch(Check::allowed);
    }
}
