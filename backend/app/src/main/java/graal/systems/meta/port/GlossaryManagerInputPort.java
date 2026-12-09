package graal.systems.meta.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.GlossaryTermAsset;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Le glossaire métier du locataire : lecture {@code /catalog/read}, écriture {@code /catalog/edit}, sur le LOCATAIRE. */
public interface GlossaryManagerInputPort {

    Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit);

    Mono<GlossaryTerm> findTermById(Tenant tenant, String id);

    Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term);

    Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm oldTerm, GlossaryTerm newTerm);

    Mono<GlossaryTerm> deleteTerm(Tenant tenant, String id);

    /** Les tables et colonnes rattachées que l'appelant lit (droit de lecture de LEUR couche). */
    Flux<GlossaryTermAsset> findAssets(Tenant tenant, String id);

    /**
     * ADR 0105, lot H9 : l'import d'un glossaire Apache Atlas ({@code /catalog/edit} sur le locataire, vérifié AVANT la
     * lecture du corps). Essai à blanc par défaut ; appliqué, crée les termes absents et garde ceux du même nom.
     */
    Mono<java.util.Map<String, Object>> importAtlas(Tenant tenant, Mono<tools.jackson.databind.JsonNode> body);
}
