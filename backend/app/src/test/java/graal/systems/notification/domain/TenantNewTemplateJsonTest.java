package graal.systems.notification.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code tenant_new.html} is a JSON card (MessageCard) posted to the internal teams' webhook. Its values
 * come from the signup form — first name, last name, company, email, phone: before the security review of
 * #1035, they were inserted into it as is. A {@code "} or a line break broke the card, or added
 * keys to it (a {@code potentialAction} link to another site). Now escaped for JSON at rendering
 * ({@code ?json_string}).
 */
class TenantNewTemplateJsonTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @Test
    @DisplayName("values with \" and \\n: the map remains valid JSON and each value comes back as is")
    void userValuesAreJsonEscaped() {
        String firstname = "Eve\", \"potentialAction\": [{\"@type\": \"OpenUri\"}], \"x\": \"";
        String lastname = "Line1\nLine2\\";
        String company = "ACME \"SA\"\t</script>";
        Map<String, Object> vars = new HashMap<>(Map.of(
                "company", company,
                "firstname", firstname,
                "lastname", lastname,
                "email", "eve\"@graal.test",
                "phone", "+33\r\n1",
                "payment_method", "Trial",
                "ticket_id", "t\"1"));
        vars.put("admin_url", "https://admin.graal.test");

        String rendered = this.renderer.renderFromTemplateAsString("tenant_new.html", vars);
        JsonNode card = new ObjectMapper().readTree(rendered);

        assertThat(card.get("summary").asString()).isEqualTo(firstname + " " + lastname + " requested a new tenant");
        JsonNode facts = card.get("sections").get(0).get("facts");
        assertThat(facts.get(0).get("value").asString()).isEqualTo(company);
        assertThat(facts.get(1).get("value").asString()).isEqualTo(firstname + " " + lastname);
        assertThat(facts.get(2).get("value").asString()).isEqualTo("eve\"@graal.test");
        assertThat(facts.get(3).get("value").asString()).isEqualTo("+33\r\n1");
        assertThat(card.get("potentialAction")).hasSize(1);
        assertThat(card.get("potentialAction").get(0).get("targets").get(0).get("uri").asString())
                .isEqualTo("https://admin.graal.test/tenants/graal-admin/tickets/t\"1");
    }
}
