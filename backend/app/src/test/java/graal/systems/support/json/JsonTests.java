package graal.systems.support.json;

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

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.PaymentMethod;
import graal.systems.core.TrialDetails;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = JsonTests.ThisTestConfiguration.class)
public class JsonTests {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    public void ticket() throws Exception {

        // Given
        Ticket ticket = new Ticket();
        ticket.setId("id-1");
        ticket.setTitle("Please, create me a tenant");
        ticket.setDescription("I need a tenant");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ticket.setCreated(now);
        ticket.setUpdated(now);
        SubscriptionDetails details = new SubscriptionDetails();
        Company company = new Company();
        company.setName("ACME");
        company.setAddress("address-1");
        company.setCountry("country-1");
        company.setCity("city-1");
        details.setCompany(company);
        Contact contact = new Contact();
        contact.setEmail("me@me.me");
        contact.setFirstName("me");
        contact.setLastName("ME");
        contact.setPassword("***");
        contact.setPhone("+33");
        details.setContact(contact);
        details.setSupportPlan("basic");
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(new TrialDetails());
        details.setPaymentMethod(paymentMethod);
        ticket.setDetails(details);

        // When
        String json = this.objectMapper.writeValueAsString(ticket);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("title", "Please, create me a tenant");
        assertThatJson(json).node("details").isObject()
                .hasFieldOrPropertyWithValue("type", "subscription");
        assertThatJson(json).node("details").node("contact").isObject()
                .hasFieldOrPropertyWithValue("email", "me@me.me");

        assertThat(this.objectMapper.readValue(json, Ticket.class)).isEqualTo(ticket);
    }

    @Configuration
    public static class ThisTestConfiguration {

        @Bean
        public ObjectMapper objectMapper() {
            // S1: the JavaTimeModule registered here no longer serves any purpose — java.time support is
            // built into jackson-databind 3 (tools.jackson.databind.ext.javatime).
            JsonMapper.Builder builder = JsonMapper.builder();
            CoreJacksonConfigurer.configure(builder);
            return builder.build();
        }
    }
}
