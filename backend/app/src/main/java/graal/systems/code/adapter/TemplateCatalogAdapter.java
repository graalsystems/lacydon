package graal.systems.code.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import reactor.core.publisher.Flux;

/**
 * La source des gabarits low-code : toutes les versions de tous les gabarits. Le catalogue est GLOBAL
 * (le même pour tous les locataires, livré avec graal-api) ; le droit de le lire se vérifie dans le
 * domaine, sur le locataire de l'appelant.
 */
public interface TemplateCatalogAdapter {

    Flux<LowCodeTemplate> findTemplates();
}
