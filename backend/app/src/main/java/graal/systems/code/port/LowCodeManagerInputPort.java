package graal.systems.code.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeAction;
import graal.systems.code.LowCodeTemplate;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * Le low-code hors graphe (2026-10-06) : la galerie de gabarits ({@code findTemplates},
 * {@code findTemplateVersions}, {@code findTemplateMetadata}, {@code GenerateTemplate}) et les actions
 * sur un DAG ({@code findTasks}, {@code applyTask}). Lire exige {@code /lowcode/read} sur le locataire,
 * rendre ou appliquer {@code /lowcode/execute} — vérifiés AVANT toute validation de l'entrée.
 */
public interface LowCodeManagerInputPort {

    /** La DERNIÈRE version de chaque gabarit, par nom. */
    Flux<LowCodeTemplate> findTemplates(Tenant tenant);

    /** Les versions d'un gabarit, de la plus ancienne à la plus récente ; vide si le gabarit n'existe pas. */
    Flux<String> findTemplateVersions(Tenant tenant, String name);

    /** Un gabarit dans une version ; vide s'il n'existe pas. */
    Mono<LowCodeTemplate> findTemplate(Tenant tenant, String name, String version);

    /**
     * Le DAG du gabarit, rempli avec {@code values} (un objet {@code {paramètre: valeur}}). Vide si le
     * gabarit n'existe pas ; 400 {@code TEMPLATE_INVALID_VALUES} si une valeur manque, est inconnue ou
     * n'a pas le type déclaré.
     */
    Mono<JsonNode> renderTemplate(Tenant tenant, String name, String version, JsonNode values);

    Flux<LowCodeAction> findTaskActions(Tenant tenant);

    /**
     * Applique une action ({@code {"type": "verify"|"code", "language": …, "dag": {…}}}) : {@code verify}
     * rend le rapport JSON du moteur, {@code code} l'archive du code généré.
     */
    Mono<Blob> applyTask(Tenant tenant, JsonNode action);
}
