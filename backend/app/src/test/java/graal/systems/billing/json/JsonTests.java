package graal.systems.billing.json;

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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.Details;
import graal.systems.core.TrialDetails;
import graal.systems.core.Views;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.json;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the mixins, the subtypes and the javax.money module of the {@code billing} service.
 *
 * <p><strong>Mind the scope</strong>: the {@code ObjectMapper} built below is a
 * BARE {@code JsonMapper}, it is not the application's. The service's mapper is assembled by
 * Spring Boot, which also applies its own policy (notably
 * {@code spring.jackson.serialization.write-dates-as-timestamps=false}, its default since Boot 2).
 * So this test says nothing about the shape of timestamps on the wire: what proves it are the handlers'
 * {@code WebTestClient} tests, and they expect ISO-8601 at S0 as at S2.</p>
 */
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = JsonTests.ThisTestConfiguration.class)
public class JsonTests {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    public void invoice() throws Exception {

        // Given
        Invoice invoice = new Invoice();

        MonetaryAmount total = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency("EUR"))
                .setNumber(BigDecimal.valueOf(10.123))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        invoice.setTotal(total);

        MonetaryAmount subTotal = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency("EUR"))
                .setNumber(BigDecimal.valueOf(8.2))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        invoice.setSubTotal(subTotal);

        invoice.setEndPeriod(Instant.ofEpochSecond(1663856562L));

        // When
        String json = this.objectMapper.writeValueAsString(invoice);

        // Then
        assertThatJson(json)
                .node("total").isObject()
                .hasFieldOrPropertyWithValue("currency", "EUR");
        assertThatJson(json).node("total.amount").isNumber().isEqualByComparingTo("10.123");
        assertThatJson(json)
                .node("sub_total").isObject()
                .hasFieldOrPropertyWithValue("currency", "EUR");
        // S2: the wire has NOT moved, the comparison has. DecimalAmountWriter frames the amount to
        // the currency's decimals (EUR -> 2), so `sub_total.amount` is 8.20 at S0 as at
        // S2 — verified by replaying this test on the pre-collapse tag. What changed is
        // json-unit 2.19 -> 6.2: numbers are now read as BigDecimal, and
        // BigDecimal.equals compares the scale (8.20 != 8.2). So we compare the value, not its
        // representation.
        assertThatJson(json).node("sub_total.amount").isNumber().isEqualByComparingTo("8.20");
        assertThat(this.objectMapper.readValue(json, Invoice.class)).isEqualTo(invoice);
    }

    @Test
    public void trial() throws Exception {

        // Given
        TrialDetails details = new TrialDetails();
        details.setExpire(Instant.ofEpochSecond(1663856562L));
        MonetaryAmount amount = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency("EUR"))
                .setNumber(BigDecimal.valueOf(8.2))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        details.setAmount(amount);

        // When
        String json = this.objectMapper.writerWithView(Views.Public.class).writeValueAsString(details);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "trial");
        // S2: BARE mapper (see the class javadoc). Jackson 2 + jackson-datatype-jsr310
        // wrote the epoch by default, Jackson 3 writes ISO-8601. On the service's wire,
        // Boot already disabled WRITE_DATES_AS_TIMESTAMPS: the HTTP response is in ISO-8601 before
        // as after the upgrade. So we align this test's expectation on what the mapper it builds
        // itself produces, without touching the contract.
        assertThatJson(json).node("expire").isEqualTo("2022-09-22T14:22:42Z");
        assertThatJson(json).node("amount").isObject()
                .hasFieldOrPropertyWithValue("currency", "EUR");
        assertThatJson(json).node("amount.amount").isNumber().isEqualByComparingTo("8.20");
        assertThat(this.objectMapper.readValue(json, Details.class)).isEqualTo(details);
    }

    @Test
    public void creditCard() throws Exception {

        // Given
        CreditCardDetails details = new CreditCardDetails();
        details.setNumber("4242 4242 4242 4242");

        // When
        String json = this.objectMapper.writerWithView(Views.Public.class).writeValueAsString(details);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "credit_card")
                // PCI: the number comes out masked (CreditCardDetails.mask), and no cvc.
                .hasFieldOrPropertyWithValue("number", "**** **** **** 4242")
                .doesNotContainKey("cvc");
        assertThat(this.objectMapper.readValue(json, Details.class)).isEqualTo(details);
    }

    @Test
    public void list() throws Exception {

        // Given
        TrialDetails details = new TrialDetails();
        details.setExpire(Instant.ofEpochSecond(1663856562L));
        List<Details> list = Arrays.asList(details);

        // When
        String json = this.objectMapper.writerFor(new TypeReference<List<Details>>() {
        }).withView(Views.Public.class).writeValueAsString(list);

        // Then
        assertThatJson(json).isArray()
                .containsExactlyInAnyOrder(
                        json("""
                                {
                                    "type":"trial",
                                    "amount":null,
                                    "expire":"2022-09-22T14:22:42Z"
                                }
                                """));
    }

    @Configuration
    public static class ThisTestConfiguration {

        @Bean
        public ObjectMapper objectMapper() {
            JsonMapper.Builder builder = JsonMapper.builder();
            builder.findAndAddModules();
            CoreJacksonConfigurer.configure(builder);
            return builder.build();
        }
    }
}
