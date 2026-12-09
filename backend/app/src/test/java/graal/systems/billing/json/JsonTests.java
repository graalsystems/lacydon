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
 * Couvre les mixins, les sous-types et le module javax.money du service {@code billing}.
 *
 * <p><strong>Attention à la portée</strong> : le {@code ObjectMapper} construit ci-dessous est un
 * {@code JsonMapper} NU, il n'est pas celui de l'application. Le mapper du service est assemblé par
 * Spring Boot, qui applique en plus sa propre politique (notamment
 * {@code spring.jackson.serialization.write-dates-as-timestamps=false}, son défaut depuis Boot 2).
 * Ce test ne dit donc rien de la forme des horodatages sur le fil : ce qui la prouve, ce sont les
 * tests {@code WebTestClient} des handlers, et ils attendent de l'ISO-8601 au S0 comme au S2.</p>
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
        // S2 : le fil n'a PAS bougé, la comparaison si. DecimalAmountWriter cadre le montant sur
        // les décimales de la devise (EUR -> 2), donc `sub_total.amount` vaut 8.20 au S0 comme au
        // S2 — vérifié en rejouant ce test sur le tag pre-collapse. Ce qui a changé, c'est
        // json-unit 2.19 -> 6.2 : les nombres sont désormais lus en BigDecimal, et
        // BigDecimal.equals compare l'échelle (8.20 != 8.2). On compare donc la valeur, pas sa
        // représentation.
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
        // S2 : mapper NU (voir le javadoc de la classe). Jackson 2 + jackson-datatype-jsr310
        // écrivaient l'epoch par défaut, Jackson 3 écrit de l'ISO-8601. Sur le fil du service,
        // Boot désactivait déjà WRITE_DATES_AS_TIMESTAMPS : la réponse HTTP est en ISO-8601 avant
        // comme après la montée. On aligne donc l'attente de ce test sur ce que produit le mapper
        // qu'il construit lui-même, sans toucher au contrat.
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
                // PCI : le numéro sort masqué (CreditCardDetails.mask), et aucun cvc.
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
