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

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import graal.systems.core.BlobMetadata;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.util.MimeType;

import java.time.Instant;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;

@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = JsonTests.ThisTestConfiguration.class)
public class JsonTests {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    public void blobMetadata() throws Exception {

        // Given
        BlobMetadata metadata = new BlobMetadata();
        metadata.setContentType(MimeType.valueOf("application/json"));

        // When
        String json = this.objectMapper.writeValueAsString(metadata);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("content_type", "application/json");
        Assertions.assertThat(this.objectMapper.readValue(json, BlobMetadata.class)).isEqualTo(metadata);
    }

    @Configuration
    public static class ThisTestConfiguration {

        @Bean
        public ObjectMapper objectMapper() {
            JsonMapper.Builder builder = JsonMapper.builder();
            builder.findAndAddModules();
            SharedJacksonConfigurer.configure(builder);
            return builder.build();
        }
    }
}
