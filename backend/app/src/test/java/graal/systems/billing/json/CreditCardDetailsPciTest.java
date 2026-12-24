// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.json;

import graal.systems.core.CreditCardDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Views;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** PCI: graal NEVER keeps or returns a card's CVC, nor its full number. */
class CreditCardDetailsPciTest {

    private static final JsonMapper MAPPER;

    static {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        MAPPER = builder.build();
    }

    private static final String RECEIVED_JSON = """
            {"id":"pm1","details":{"type":"credit_card","number":"4242 4242 4242 4242","cvc":"123","expiration_month":"12"}}
            """;

    @Test
    @DisplayName("a received cvc is ignored and the number masked on read: neither in memory, nor in the database, nor in the response")
    void cvcIsDroppedAndNumberMaskedOnRead() {
        PaymentMethod paymentMethod = MAPPER.readValue(RECEIVED_JSON, PaymentMethod.class);
        CreditCardDetails card = (CreditCardDetails) paymentMethod.getDetails();
        assertThat(card.getNumber()).isEqualTo("**** **** **** 4242");

        // What the R2DBC adapter writes (no view) and what the handlers return (Public, Internal).
        for (String written : new String[]{
                MAPPER.writeValueAsString(paymentMethod),
                MAPPER.writerWithView(Views.Public.class).writeValueAsString(paymentMethod),
                MAPPER.writerWithView(Views.Internal.class).writeValueAsString(paymentMethod)}) {
            assertThat(written).doesNotContain("cvc").doesNotContain("123").doesNotContain("4242 4242 4242 4242")
                    .contains("**** **** **** 4242");
        }
    }

    @Test
    @DisplayName("the mask is idempotent and keeps only the last four digits")
    void maskIsIdempotent() {
        assertThat(CreditCardDetails.mask("4242-4242-4242-4242")).isEqualTo("**** **** **** 4242");
        assertThat(CreditCardDetails.mask(CreditCardDetails.mask("5555555555554444"))).isEqualTo("**** **** **** 4444");
        assertThat(CreditCardDetails.mask("12")).isEqualTo("****");
        assertThat(CreditCardDetails.mask(null)).isNull();
    }
}
