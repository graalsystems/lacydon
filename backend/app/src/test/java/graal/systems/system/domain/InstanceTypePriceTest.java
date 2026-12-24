package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.InstanceType;
import graal.systems.system.adapter.InstanceTypePriceAdapter;
import graal.systems.system.adapter.InstanceTypeRepositoryAdapter;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue tranibor-agents#104: {@code GET /instance-types} carries the per-minute price that an agent's spending
 * guardrail uses, so that an agent computes its worst case BEFORE launching. Without a price for a type: the
 * field is absent (NON_EMPTY, ADR 0014), never zero; the schedulers read the catalog without prices.
 */
class InstanceTypePriceTest {

    private static final ObjectMapper MAPPER;

    static {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        MAPPER = builder.build();
    }

    private final InstanceTypeRepositoryAdapter repository = mock(InstanceTypeRepositoryAdapter.class);
    private final InstanceTypePriceAdapter prices = mock(InstanceTypePriceAdapter.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<InstanceTypePriceAdapter> provider = mock(ObjectProvider.class);
    private final InstanceTypeManager manager = new InstanceTypeManager(this.repository, mock(RbacService.class), this.provider);
    private final Tenant tenant = new Tenant();

    InstanceTypePriceTest() {
        this.tenant.setId("t");
        when(this.provider.getIfAvailable()).thenReturn(this.prices);
        when(this.repository.findInstanceTypes(any())).thenAnswer(i -> Flux.just(type("small"), type("mystery")));
        when(this.repository.findInstanceTypeById(any(), any())).thenAnswer(i -> Mono.just(type(i.getArgument(1))));
        when(this.prices.prices(any())).thenReturn(Mono.just(new InstanceTypePriceAdapter.Prices(Map.of("small", new BigDecimal("0.0100000000")), "EUR")));
    }

    static InstanceType type(String id) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setGeneration(1);
        type.setFamily("standard");
        type.setCpus(2);
        type.setMemory(DataSize.ofGigabytes(8));
        type.setStorage(DataSize.ofGigabytes(20));
        return type;
    }

    @Test
    @DisplayName("the API catalog carries the price from the guardrail's price list; a type without a price carries none (no currency either)")
    void theListCarriesTheGuardPrice() {
        List<InstanceType> types = this.manager.findPricedInstanceTypes(this.tenant).collectList().block();
        assertThat(types).hasSize(2);
        assertThat(types.get(0).getPricePerMinute()).isEqualByComparingTo("0.01");
        assertThat(types.get(0).getPriceCurrency()).isEqualTo("EUR");
        assertThat(types.get(1).getPricePerMinute()).isNull();
        assertThat(types.get(1).getPriceCurrency()).isNull();

        InstanceType one = this.manager.findPricedInstanceTypeById(this.tenant, "small").block();
        assertThat(one.getPricePerMinute()).isEqualByComparingTo("0.01");
    }

    @Test
    @DisplayName("the schedulers read the catalog WITHOUT prices: the price list is not read")
    void schedulersDoNotReadThePriceGrid() {
        assertThat(this.manager.findInstanceTypes(this.tenant).collectList().block())
                .allSatisfy(t -> assertThat(t.getPricePerMinute()).isNull());
        verify(this.prices, never()).prices(any());
    }

    @Test
    @DisplayName("unreadable price list or missing bridge: the catalog is returned without prices (never zero), not as an error")
    void anUnreadableGridLeavesThePriceOut() {
        when(this.prices.prices(any())).thenReturn(Mono.error(new IllegalStateException("billing down")));
        assertThat(this.manager.findPricedInstanceTypes(this.tenant).collectList().block())
                .hasSize(2).allSatisfy(t -> assertThat(t.getPricePerMinute()).isNull());
        when(this.provider.getIfAvailable()).thenReturn(null);
        assertThat(this.manager.findPricedInstanceTypes(this.tenant).collectList().block())
                .hasSize(2).allSatisfy(t -> assertThat(t.getPricePerMinute()).isNull());
    }

    @Test
    @DisplayName("on the wire: price_per_minute and price_currency when a price exists, absent otherwise; a POST that carries them does not write them")
    void wireFormat() throws Exception {
        InstanceType small = InstanceTypeManager.priced(type("small"),
                new InstanceTypePriceAdapter.Prices(Map.of("small", new BigDecimal("0.0100000000")), "EUR"));
        String json = MAPPER.writeValueAsString(small);
        assertThat(json).contains("\"price_per_minute\":0.0100000000").contains("\"price_currency\":\"EUR\"")
                .doesNotContain("pricePerMinute");

        String unpriced = MAPPER.writeValueAsString(type("mystery"));
        assertThat(unpriced).doesNotContain("price_per_minute").doesNotContain("price_currency");

        InstanceType posted = MAPPER.readValue("""
                {"id": "x", "cpus": 2, "memory": "8GB", "price_per_minute": 0, "price_currency": "EUR"}""", InstanceType.class);
        assertThat(posted.getPricePerMinute()).isNull();
        assertThat(posted.getPriceCurrency()).isNull();
    }
}
