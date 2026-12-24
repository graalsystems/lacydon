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
     * S2 — {@code pageable} is removed from the response, and this is not a matter of convenience.
     *
     * <p><strong>The defect.</strong> {@code new PageImpl<>(list)} builds a page whose
     * {@code Pageable} is {@code Pageable.unpaged()}. Up to Spring Data 2.6,
     * {@code org.springframework.data.domain.Unpaged} was an <strong>enum</strong>: Jackson
     * serialized it as the string {@code "INSTANCE"} without ever calling an accessor. Since
     * Spring Data 3, it is a <strong>class</strong>, serialized like a bean — and
     * {@code Unpaged.getPageNumber()} throws {@code UnsupportedOperationException}. Measured result:
     * {@code GET /api/v1/datawarehouses} answered <strong>500</strong>
     * ({@code EncodingException: JSON encoding error (was UnsupportedOperationException)},
     * chain {@code PageImpl["pageable"] -> Unpaged["number"]}). It is one of the regressions that
     * S1 had not explained.
     *
     * <p><strong>Why removal rather than a patch-up.</strong> {@code pageable} is
     * <strong>not in the contract</strong>: {@code protocol/common-v100.yaml} declares for
     * {@code Page} the properties {@code number}, {@code size}, {@code total}, {@code first},
     * {@code last}, {@code pages} and {@code query} — never {@code pageable}. The front-end client is
     * generated from {@code merged.yaml}: it cannot read it. And the only two pieces of information
     * it carried, {@code number} and {@code size}, remain exposed by {@code PageImpl}
     * itself, which computes them without touching the {@code Pageable} when the page is not paged.
     */
    @JsonIgnore
    abstract Pageable getPageable();
}
