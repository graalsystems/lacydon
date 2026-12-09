package graal.systems.core.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

@JsonView(Views.Public.class)
public abstract class PageMixin {

    @JsonProperty("total")
    abstract long getTotalElements();

    @JsonProperty("pages")
    abstract int getTotalPages();

    @JsonIgnore
    private Sort sort;

    /**
     * S2 — {@code pageable} est retiré de la réponse, et ce n'est pas un choix de confort.
     *
     * <p><strong>Le défaut.</strong> {@code new PageImpl<>(liste)} construit une page dont le
     * {@code Pageable} est {@code Pageable.unpaged()}. Jusqu'à Spring Data 2.6,
     * {@code org.springframework.data.domain.Unpaged} était une <strong>enum</strong> : Jackson la
     * sérialisait comme la chaîne {@code "INSTANCE"} sans jamais appeler un accesseur. Depuis
     * Spring Data 3, c'est une <strong>classe</strong>, sérialisée comme un bean — et
     * {@code Unpaged.getPageNumber()} lève {@code UnsupportedOperationException}. Résultat mesuré :
     * {@code GET /api/v1/datawarehouses} répondait <strong>500</strong>
     * ({@code EncodingException: JSON encoding error (was UnsupportedOperationException)},
     * chaîne {@code PageImpl["pageable"] -> Unpaged["number"]}). C'est l'une des régressions que le
     * S1 n'avait pas expliquées.
     *
     * <p><strong>Pourquoi le retrait plutôt qu'un rattrapage.</strong> {@code pageable} n'est
     * <strong>pas dans le contrat</strong> : {@code protocol/common-v100.yaml} déclare pour
     * {@code Page} les propriétés {@code number}, {@code size}, {@code total}, {@code first},
     * {@code last}, {@code pages} et {@code query} — jamais {@code pageable}. Le client front est
     * généré depuis {@code merged.yaml} : il ne peut pas le lire. Et les deux seules informations
     * qu'il portait, {@code number} et {@code size}, restent exposées par {@code PageImpl}
     * lui-même, qui les calcule sans toucher au {@code Pageable} quand la page n'est pas paginée.
     */
    @JsonIgnore
    abstract Pageable getPageable();
}
