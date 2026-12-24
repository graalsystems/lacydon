package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;

/**
 * The billing model of a deployment ({@code graal.billing.mode} ← {@code GRAAL_BILLING_MODE}, chart value
 * {@code billing.mode}) — ADR 0089 ({@code
 * docs/adr/0089-usage-billing-in-saas-vcpu-subscription-on-premises.md}).
 *
 * <ul>
 *   <li>{@link #SAAS} ({@code saas}): graal.systems, operated by the vendor. Each tenant is billed by usage, on
 *       the vendor's price grid; monthly invoices issued automatically ({@code MonthlyInvoiceIssuer}) in
 *       addition to {@code POST /invoices};</li>
 *   <li>{@link #SELF_HOSTED} ({@code self-hosted}, the DEFAULT): installation at the customer's, who pays the
 *       vendor a per-vCPU subscription billed outside the product. The usage engine is used for internal
 *       chargeback (costs, usage, prices, estimates); the vendor's invoice writes answer 501 {@code
 *       feature_disabled} ({@code EditorBillingOperations}).</li>
 * </ul>
 *
 * <p>An unknown value stops startup, naming it ({@link #parse}): a misspelled mode must not
 * silently fall back to one or the other. An EMPTY value (variable present without a value, rule 7 of
 * {@code backend/CLAUDE.md}) means the default, {@code self-hosted}.</p>
 */
public enum BillingMode {

    SAAS("saas"),
    SELF_HOSTED("self-hosted");

    /** The Spring property. */
    public static final String PROPERTY = "graal.billing.mode";

    private final String value;

    BillingMode(String value) {
        this.value = value;
    }

    /** The value written in the configuration: {@code saas} or {@code self-hosted}. */
    public String value() {
        return this.value;
    }

    public boolean isSaas() {
        return this == SAAS;
    }

    /**
     * {@code saas} or {@code self-hosted} (case and spaces ignored); empty or absent: {@code self-hosted}. Any other
     * value throws {@link IllegalArgumentException}, naming the variable and the accepted values.
     */
    public static BillingMode parse(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return SELF_HOSTED;
        }
        for (BillingMode mode : values()) {
            if (mode.value.equals(v)) {
                return mode;
            }
        }
        throw new IllegalArgumentException(PROPERTY + " (GRAAL_BILLING_MODE) = “" + raw.trim()
                + "”: unknown billing mode (expected: saas or self-hosted, ADR 0089)");
    }

    @Override
    public String toString() {
        return this.value;
    }
}
