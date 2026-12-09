package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;

/**
 * Le modèle de facturation d'un déploiement ({@code graal.billing.mode} ← {@code GRAAL_BILLING_MODE}, valeur du chart
 * {@code billing.mode}) — ADR 0089 ({@code docs/adr/0089-facturation-a-l-usage-en-saas-abonnement-au-vcpu-chez-le-client.md}).
 *
 * <ul>
 *   <li>{@link #SAAS} ({@code saas}) : graal.systems, opéré par l'éditeur. Chaque locataire est facturé à l'usage, à la
 *       grille de l'éditeur ; factures mensuelles émises automatiquement ({@code MonthlyInvoiceIssuer}) en plus de
 *       {@code POST /invoices} ;</li>
 *   <li>{@link #SELF_HOSTED} ({@code self-hosted}, le DÉFAUT) : installation chez le client, qui paie à l'éditeur un
 *       abonnement au vCPU facturé hors du produit. Le moteur d'usage sert à la refacturation interne (coûts, usages,
 *       prix, estimations) ; les écritures de factures de l'éditeur répondent 501 {@code feature_disabled}
 *       ({@code EditorBillingOperations}).</li>
 * </ul>
 *
 * <p>Une valeur inconnue arrête le démarrage en la nommant ({@link #parse}) : un mode mal orthographié ne doit pas
 * retomber en silence sur l'un ou l'autre. Une valeur VIDE (variable présente sans valeur, règle 7 de
 * {@code backend/CLAUDE.md}) vaut le défaut, {@code self-hosted}.</p>
 */
public enum BillingMode {

    SAAS("saas"),
    SELF_HOSTED("self-hosted");

    /** La propriété Spring. */
    public static final String PROPERTY = "graal.billing.mode";

    private final String value;

    BillingMode(String value) {
        this.value = value;
    }

    /** La valeur écrite dans la configuration : {@code saas} ou {@code self-hosted}. */
    public String value() {
        return this.value;
    }

    public boolean isSaas() {
        return this == SAAS;
    }

    /**
     * {@code saas} ou {@code self-hosted} (casse et espaces ignorés) ; vide ou absent : {@code self-hosted}. Toute autre
     * valeur lève {@link IllegalArgumentException} en nommant la variable et les valeurs admises.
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
        throw new IllegalArgumentException(PROPERTY + " (GRAAL_BILLING_MODE) = « " + raw.trim()
                + " » : mode de facturation inconnu (attendu : saas ou self-hosted, ADR 0089)");
    }

    @Override
    public String toString() {
        return this.value;
    }
}
