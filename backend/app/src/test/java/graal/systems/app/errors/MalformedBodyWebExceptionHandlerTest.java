// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.errors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.codec.DecodingException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class MalformedBodyWebExceptionHandlerTest {

    @Test
    @DisplayName("a read error OUTSIDE the request body (unreadable database row) remains a 500")
    void readErrorOutsideTheRequestIsNotAClientError() {
        RuntimeException fromDatabase = null;
        try {
            JsonMapper.builder().build().readTree("{\"broken");
        } catch (JacksonException e) {
            fromDatabase = new RuntimeException(e); // like JsonUtils.parseJson
        }
        assertThat(fromDatabase).isNotNull();
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(fromDatabase)).isFalse();
    }

    @Test
    @DisplayName("a Spring DecodingException (body codec) is a client fault")
    void decodingExceptionIsAClientError() {
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(new DecodingException("JSON decoding error"))).isTrue();
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(new IllegalStateException("other"))).isFalse();
    }
}
