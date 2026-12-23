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
 * The bodies of public responses built by hand (2026-11-04): fixed order, and an absent value never
 * throws (the earlier {@code Map.of}s threw on a {@code null} and changed order from one JVM to
 * another). The realm lookup has its proof in a real context: {@code PublicTenantLookupContextTest}.
 */
class PublicLookupBodiesTest {

    @Test
    @DisplayName("lookup by domain: id, realm, domain in this order; an absent realm is not written")
    void domainLookup() {
        assertThat(StyleHandler.domainLookup("t1", "r1", " Data.Example.FR ", Map.of()).keySet())
                .containsExactly("id", "realm", "domain");
        assertThat(StyleHandler.domainLookup("t1", "r1", " Data.Example.FR ", Map.of()).get("domain")).isEqualTo("data.example.fr");
        assertThat(StyleHandler.domainLookup("t1", null, "d.fr", Map.of())).containsOnlyKeys("id", "domain");
        assertThat(StyleHandler.domainLookup("t1", "r1", "d.fr", Map.of("brand_name", "Acme"))).containsKey("brand");
    }

    @Test
    @DisplayName("endpoints: the four keys, in this order; absent or null → empty string")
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
