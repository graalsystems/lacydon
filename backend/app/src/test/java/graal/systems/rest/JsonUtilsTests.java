package graal.systems.rest;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import graal.systems.core.json.SharedJacksonConfigurer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers the Jackson 3 → text → Jackson 2 traversal of {@link JsonUtils}.
 * <p>
 * This test exists because the 16 {@code PATCH} requests of the repository's 8 {@code WebTestClient}
 * classes only exercise {@code replace} and {@code add}, on eight entities none of which carries a
 * {@code BigDecimal}. They validate the plumbing; they validate neither decimal fidelity
 * nor the behavior of the {@code test} operation, which are precisely the two points where the text
 * bridge could diverge.
 */
class JsonUtilsTests {

    /**
     * The application's mapper, assembled by the SAME configurator as the services
     * ({@code SharedJacksonConfigurer}, called by the nine {@code CoreJacksonConfigurer} through the
     * {@code JsonMapperBuilderCustomizer} of each {@code JacksonConfiguration}). That is what
     * makes half (1) of the scale fix verifiable here: if someone removes
     * {@code USE_BIG_DECIMAL_FOR_FLOATS} from {@code SharedJacksonConfigurer}, the test goes red.
     */
    private final ObjectMapper objectMapper = configuredLikeTheApplication();

    private static ObjectMapper configuredLikeTheApplication() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        return builder.build();
    }

    private JsonPatch patch(String json) {
        return JsonUtils.toJsonPatch(this.objectMapper.readTree(json));
    }

    /**
     * The hard point: the scale of a {@code BigDecimal} survives the round trip.
     * <p>
     * The original code, entirely in Jackson 2, wrote {@code 1E+1} for {@code 10.00} because
     * the node factory applies {@code stripTrailingZeros()}. The bridge disables that
     * behavior: this test would fail on the code from before the upgrade.
     */
    @Test
    void the_scale_of_a_BigDecimal_survives_the_bridge() {
        Invoice beforeValue = new Invoice("F-1", new BigDecimal("10.00"), 5L);

        Invoice after = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/reference","value":"F-2"}]
                """), beforeValue, Invoice.class);

        assertThat(after.reference()).isEqualTo("F-2");
        assertThat(after.amount()).isEqualByComparingTo("10.00");
        assertThat(after.amount().toPlainString()).isEqualTo("10.00");
    }

    /**
     * S2 — the limitation is lifted: an amount written BY the patch now keeps its scale.
     * <p>
     * Before: {@code PATCH /invoices/x} with
     * {@code {"op":"replace","path":"/amount","value":19.90}} stored {@code 19.9}, because
     * <strong>Jackson 3 reads floats as {@code double} by default</strong>. When WebFlux
     * decoded the {@code PATCH} body into a {@code JsonNode}, {@code 19.90} had already become
     * {@code 19.9} before {@code toJsonPatch} was called: the information was destroyed
     * upstream, and no setting of the bridge mapper could recover it.
     * <p>
     * The fix consists of two <strong>inseparable</strong> halves, both in place:
     * <ol>
     *   <li>{@code USE_BIG_DECIMAL_FOR_FLOATS} on the application {@code JsonMapper} — set only
     *       once, in {@code SharedJacksonConfigurer}, hence inherited by the nine services;</li>
     *   <li>in {@link JsonUtils#toJsonPatch}, deserializing the patch with the bridge mapper
     *       instead of {@code JsonPatch.fromJson}, which delegates to a static {@code ObjectReader} of
     *       {@code jackson-coreutils} built on {@code JsonNodeFactory.instance}, hence with
     *       {@code stripTrailingZeros()} active.</li>
     * </ol>
     * Half (1) without (2) has no effect — it is a silent trap, and that is what
     * {@link #half_1_alone_is_not_enough()} locks down.
     */
    @Test
    void an_amount_written_by_the_patch_keeps_its_scale() {
        Invoice after = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/amount","value":19.90}]
                """), new Invoice("F-1", new BigDecimal("10.00"), 5L), Invoice.class);

        assertThat(after.amount()).isEqualByComparingTo("19.90");
        assertThat(after.amount().toPlainString())
                .as("the scale survives decoding AND the bridge — see the javadoc")
                .isEqualTo("19.90");
    }

    /**
     * Proof that the two halves are inseparable: with the SAME application mapper (half 1
     * in place), but going through {@code JsonPatch.fromJson} again (half 2 removed), the scale
     * is lost again. If one day someone "simplifies" {@code toJsonPatch} by going back to
     * {@code fromJson}, this test stays green and
     * {@link #an_amount_written_by_the_patch_keeps_its_scale()} goes red: the pair tells the
     * truth.
     */
    @Test
    void half_1_alone_is_not_enough() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper jackson2 =
                new com.fasterxml.jackson.databind.ObjectMapper();
        JsonPatch withoutHalf2 = JsonPatch.fromJson(jackson2.readTree("""
                [{"op":"replace","path":"/amount","value":19.90}]
                """));

        Invoice after = JsonUtils.applyPatch(this.objectMapper, withoutHalf2,
                new Invoice("F-1", new BigDecimal("10.00"), 5L), Invoice.class);

        assertThat(after.amount()).isEqualByComparingTo("19.90");
        assertThat(after.amount().toPlainString())
                .as("without half 2, JsonNodeFactory.instance applies stripTrailingZeros()")
                .isEqualTo("19.9");
    }

    /**
     * The decoding of the request body really is the one that produces a {@code DecimalNode}: this is
     * half (1), taken at the source. Without {@code USE_BIG_DECIMAL_FOR_FLOATS}, {@code readTree}
     * returns a {@code DoubleNode} and {@code 19.90} is already {@code 19.9} here.
     */
    @Test
    void the_application_mapper_reads_floats_as_BigDecimal() {
        JsonNode value = this.objectMapper.readTree("""
                {"amount":19.90}
                """).get("amount");

        assertThat(value.isBigDecimal()).isTrue();
        assertThat(value.decimalValue().toPlainString()).isEqualTo("19.90");
    }

    /** The four other operations of RFC 6902 cross the bridge unharmed. */
    @Test
    void add_remove_move_and_copy_operations_cross_the_bridge() {
        Invoice origin = new Invoice("F-1", new BigDecimal("10.00"), 5L);

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"add","path":"/reference","value":"F-3"}]
                """), origin, Invoice.class).reference()).isEqualTo("F-3");

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"remove","path":"/reference"}]
                """), origin, Invoice.class).reference()).isNull();

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"copy","from":"/reference","path":"/label"}]
                """), origin, Invoice.class).label()).isEqualTo("F-1");

        Invoice moved = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"move","from":"/reference","path":"/label"}]
                """), origin, Invoice.class);
        assertThat(moved.label()).isEqualTo("F-1");
        assertThat(moved.reference()).isNull();
    }

    /**
     * The accepted change of behavior: {@code test} on a {@code long} field with a small
     * value. The bridge reads {@code 5} back as an {@code IntNode} where {@code convertValue} produced a
     * {@code LongNode}, and {@code JsonNumEquals} compares integers with {@code equals()}. Before the
     * upgrade this {@code test} failed; it now succeeds, which is the behavior required
     * by RFC 6902.
     */
    @Test
    void a_test_on_a_long_field_now_succeeds() {
        Invoice origin = new Invoice("F-1", new BigDecimal("10.00"), 5L);

        Invoice after = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"test","path":"/version","value":5},
                 {"op":"replace","path":"/reference","value":"F-4"}]
                """), origin, Invoice.class);

        assertThat(after.reference()).isEqualTo("F-4");
    }

    /** A {@code test} that does not pass does surface as a {@link JsonPatchException}, not wrapped. */
    @Test
    void a_failing_test_raises_a_JsonPatchException() {
        Invoice origin = new Invoice("F-1", new BigDecimal("10.00"), 5L);

        assertThatThrownBy(() -> JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"test","path":"/reference","value":"OTHER"}]
                """), origin, Invoice.class))
                .isInstanceOf(JsonPatchException.class);
    }

    /** An absent path also surfaces as a {@link JsonPatchException}, as before the upgrade. */
    @Test
    void a_missing_path_raises_a_JsonPatchException() {
        assertThatThrownBy(() -> JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/unknown","value":1}]
                """), new Invoice("F-1", new BigDecimal("10.00"), 5L), Invoice.class))
                .isInstanceOf(JsonPatchException.class);
    }

    /** Non-ASCII characters and escapes cross the bridge identically. */
    @Test
    void non_ascii_characters_cross_the_bridge() {
        Invoice after = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/label","value":"Prestation « été » — 100 %\\n2e line"}]
                """), new Invoice("F-1", new BigDecimal("10.00"), 5L), Invoice.class);

        assertThat(after.label()).isEqualTo("Prestation « été » — 100 %\n2e line");
    }

    /** The patch document itself does go from Jackson 3 to Jackson 2. */
    @Test
    void toJsonPatch_accepts_a_Jackson_3_tree() {
        JsonNode document = this.objectMapper.readTree("""
                [{"op":"replace","path":"/reference","value":"F-5"}]
                """);

        assertThat(JsonUtils.toJsonPatch(document)).isNotNull();
    }

    /** Test entity: an id, a decimal amount and an integer version number. */
    public static final class Invoice {

        private String reference;
        private String label;
        private BigDecimal amount;
        private long version;

        public Invoice() {
        }

        Invoice(String reference, BigDecimal amount, long version) {
            this.reference = reference;
            this.amount = amount;
            this.version = version;
        }

        public String getReference() {
            return this.reference;
        }

        public void setReference(String reference) {
            this.reference = reference;
        }

        public String getLabel() {
            return this.label;
        }

        public void setLabel(String label) {
            this.label = label;
        }

        public BigDecimal getAmount() {
            return this.amount;
        }

        public void setAmount(BigDecimal amount) {
            this.amount = amount;
        }

        public long getVersion() {
            return this.version;
        }

        public void setVersion(long version) {
            this.version = version;
        }

        String reference() {
            return this.reference;
        }

        String label() {
            return this.label;
        }

        BigDecimal amount() {
            return this.amount;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Invoice another)) {
                return false;
            }
            return this.version == another.version
                    && Objects.equals(this.reference, another.reference)
                    && Objects.equals(this.label, another.label)
                    && Objects.equals(this.amount, another.amount);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.reference, this.label, this.amount, this.version);
        }
    }
}
