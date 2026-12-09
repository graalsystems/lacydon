package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les corps des réponses publiques construits à la main (2026-11-04) : ordre fixe, et une valeur absente ne fait
 * jamais lever (les {@code Map.of} d'avant levaient sur un {@code null} et changeaient d'ordre d'une JVM à
 * l'autre). Le lookup du realm a sa preuve en vrai contexte : {@code PublicTenantLookupContextTest}.
 */
class PublicLookupBodiesTest {

    @Test
    @DisplayName("lookup par domaine : id, realm, domain dans cet ordre ; un realm absent n'est pas écrit")
    void domainLookup() {
        assertThat(StyleHandler.domainLookup("t1", "r1", " Data.Exemple.FR ", Map.of()).keySet())
                .containsExactly("id", "realm", "domain");
        assertThat(StyleHandler.domainLookup("t1", "r1", " Data.Exemple.FR ", Map.of()).get("domain")).isEqualTo("data.exemple.fr");
        assertThat(StyleHandler.domainLookup("t1", null, "d.fr", Map.of())).containsOnlyKeys("id", "domain");
        assertThat(StyleHandler.domainLookup("t1", "r1", "d.fr", Map.of("brand_name", "Acme"))).containsKey("brand");
    }

    @Test
    @DisplayName("endpoints : les quatre clés, dans cet ordre ; absente ou nulle → chaîne vide")
    void endpoints() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("streaming-endpoint", "wss://s");
        metadata.put("api-endpoint-internal", null);
        Map<String, String> body = EnvHandler.endpoints(metadata);
        assertThat(body.keySet()).containsExactly("api-endpoint", "api-endpoint-internal", "streaming-endpoint",
                "streaming-endpoint-internal");
        assertThat(body).containsEntry("api-endpoint", "").containsEntry("api-endpoint-internal", "")
                .containsEntry("streaming-endpoint", "wss://s");
    }
}
