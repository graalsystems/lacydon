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
 * {@code tenant_new.html} est une carte JSON (MessageCard) postée au webhook des équipes internes. Les valeurs y
 * viennent du formulaire d'inscription — prénom, nom, société, courriel, téléphone : avant la revue sécurité de
 * #1035, elles y étaient insérées telles quelles. Un {@code "} ou un saut de ligne cassait la carte, ou y ajoutait
 * des clés (lien {@code potentialAction} vers un autre site). Désormais échappées pour JSON au rendu
 * ({@code ?json_string}).
 */
class TenantNewTemplateJsonTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @Test
    @DisplayName("valeurs avec \" et \\n : la carte reste un JSON valide et chaque valeur revient telle quelle")
    void userValuesAreJsonEscaped() {
        String firstname = "Eve\", \"potentialAction\": [{\"@type\": \"OpenUri\"}], \"x\": \"";
        String lastname = "Ligne1\nLigne2\\";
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
