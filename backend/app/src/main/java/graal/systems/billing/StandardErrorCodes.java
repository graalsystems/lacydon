package graal.systems.billing;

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

import graal.systems.core.Error;
import graal.systems.core.InternalException;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum StandardErrorCodes {
    TENANT_NOT_FOUND("TENANT_NOT_FOUND", "Tenant %s doesn't exist"),
    SUBSCRIPTION_ALREADY_EXISTING("SUBSCRIPTION_ALREADY_EXISTING", "Subscription already exist %s/%s"),
    SUBSCRIPTION_NOT_FOUND("SUBSCRIPTION_NOT_FOUND", "Subscription %s doesn't exist"),
    CAN_NOT_CANCEL_SUBSCRIPTION("CAN_NOT_CANCEL_SUBSCRIPTION", "Can not cancel subscription %s"),
    INVOICE_NOT_FOUND("INVOICE_NOT_FOUND", "Invoice %s doesn't exist"),
    INVOICE_ALREADY_PAID("INVOICE_ALREADY_PAID", "Invoice %s already paid"),
    INVOICE_CANCELLED("INVOICE_CANCELLED", "Invoice %s cancelled"),
    PAYMENT_METHOD_NOT_FOUND("PAYMENT_METHOD_NOT_FOUND", "No payment method found %s"),
    PAYMENT_VALID_METHOD_NOT_FOUND("PAYMENT_VALID_METHOD_NOT_FOUND", "No valid payment method found"),
    CAN_NOT_DELETE_FAVORITE("CAN_NOT_DELETE_FAVORITE", "Can not delete favorite payment method"),
    CAN_NOT_SET_FAVORITE("CAN_NOT_SET_FAVORITE", "Can not set favorite payment method"),
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory"),
    INVALID_PAYMENT_METHOD("INVALID_PAYMENT_METHOD", "Invalid payment method %s"),
    USAGE_NOT_RECORDED("USAGE_NOT_RECORDED", "Usage not recorded"),
    CUSTOMER_NOT_FOUND("CUSTOMER_NOT_FOUND", "Customer not found for tenant %s"),
    // un seul argument partout : « %s/%s » levait MissingFormatArgumentException, donc tout 404 d'un prix était un 500
    PRICE_NOT_FOUND("PRICE_NOT_FOUND", "Price %s doesn't exist"),
    // 2026-10-06 (feat/501-facturation) : un prix appliqué à l'usage d'un locataire abonné ne se supprime pas
    PRICE_IN_USE("PRICE_IN_USE", "Price %s is used by an active subscription"),
    PRICE_INVALID("PRICE_INVALID", "Invalid price %s: %s"),
    SUBSCRIPTION_INVALID("SUBSCRIPTION_INVALID", "Invalid subscription %s: %s"),
    NOT_IMPLEMENTED("NOT_IMPLEMENTED", "Not implemented"),
    UNAUTHORIZED("UNAUTHORIZED", "Not authorized"),
    // L01 (2026-10-10) : génération des factures, fournisseur de paiement, règlement à la main.
    INVOICE_ALREADY_EXISTS("INVOICE_ALREADY_EXISTS", "Invoice %s already covers this period"),
    INVOICE_GENERATION_FAILED("INVOICE_GENERATION_FAILED", "Invoice can not be generated: %s"),
    TRANSACTION_NOT_FOUND("TRANSACTION_NOT_FOUND", "Transaction %s doesn't exist"),
    TRANSACTION_NOT_SETTLEABLE("TRANSACTION_NOT_SETTLEABLE", "Transaction %s can not be settled by hand: %s"),
    PAYMENT_PROVIDER_UNSUPPORTED("PAYMENT_PROVIDER_UNSUPPORTED", "Payment method %s is not supported by the %s payment provider"),
    MANDATE_INVALID("MANDATE_INVALID", "Invalid SEPA mandate %s: %s"),
    // L01 vague 2 (ADR 0038) : avoirs, prélèvements SEPA.
    INVOICE_ISSUED("INVOICE_ISSUED", "Invoice %s is issued: it is cancelled by a credit note (POST /invoices/%s/credit-notes), never deleted"),
    INVOICE_NOT_PAYABLE("INVOICE_NOT_PAYABLE", "Invoice %s can not be paid: %s"),
    SEPA_CREDITOR_NOT_CONFIGURED("SEPA_CREDITOR_NOT_CONFIGURED", "SEPA creditor not configured: issuer name, bank IBAN and creditor identifier (ICS) are required"),
    SEPA_COLLECTION_DATE_INVALID("SEPA_COLLECTION_DATE_INVALID", "Invalid collection date %s"),
    UNKNOWN("UNKNOWN", "Unknown error");

    private final String code;
    private final String message;

    public Error getError(String... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted(args));
        return error;
    }

    public InternalException wrapAsException(String... args) {
        Error error =  getError(args);
        return new InternalException(error);
    }
}
