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
    @DisplayName("une erreur de lecture HORS du corps de requête (ligne en base illisible) reste un 500")
    void readErrorOutsideTheRequestIsNotAClientError() {
        RuntimeException fromDatabase = null;
        try {
            JsonMapper.builder().build().readTree("{\"cassé");
        } catch (JacksonException e) {
            fromDatabase = new RuntimeException(e); // comme JsonUtils.parseJson
        }
        assertThat(fromDatabase).isNotNull();
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(fromDatabase)).isFalse();
    }

    @Test
    @DisplayName("une DecodingException de Spring (codec du corps) est une faute du client")
    void decodingExceptionIsAClientError() {
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(new DecodingException("JSON decoding error"))).isTrue();
        assertThat(MalformedBodyWebExceptionHandler.isMalformedBody(new IllegalStateException("autre"))).isFalse();
    }
}
