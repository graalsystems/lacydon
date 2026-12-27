package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Contact;
import graal.systems.core.Metadata;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a subscription request ({@code POST /tickets}, often anonymous) keeps as SECRET in its ticket
 * until the tenant is created (2026-10-19):
 * <ul>
 *   <li>the contact's <b>password</b>, the future administrator of the tenant: SEALED under the platform's
 *       vault (ADR 0015) as soon as the ticket is created, and at every rewrite; never in clear in the
 *       persisted ticket. Unsealed by {@code ActionManager} for the single call that creates the user,
 *       then removed from the ticket before its closure is written;</li>
 *   <li>for a declared SEPA direct debit: the sealed IBAN and the proof of consent (metadata of the
 *       means of payment, {@code SignupSepaMandate}).</li>
 * </ul>
 * <p>None of this goes out through the API: {@link #forApi} returns a copy of the ticket without password
 * (sealed or not), without IBAN seal and without proof — only the masked IBAN remains. The domain object is
 * not touched (a PATCH re-reads the stored ticket, seals included).</p>
 */
public final class SubscriptionTicketSecrets {

    public static final String SEALED_IBAN = "sepa_sealed_iban";
    public static final String SIGNED_IP = "sepa_signed_ip";
    public static final String SIGNED_USER_AGENT = "sepa_signed_user_agent";
    static final List<String> INTERNAL_KEYS = List.of(SEALED_IBAN, SIGNED_IP, SIGNED_USER_AGENT);

    /** Key of the password seal: the same at sealing and at opening. */
    public static final String PASSWORD_SEAL_KEY = "subscription:contact:password";

    /** Key of the IBAN seal of a declared mandate ({@code SignupSepaMandate}). */
    public static final String IBAN_SEAL_KEY = "subscription:sepa-mandate:iban";

    private SubscriptionTicketSecrets() {
    }

    /** The platform vault, without metadata: always the encrypted store in the database (never Vault). */
    public static Tenant platform() {
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        return tenant;
    }

    /** Seals in place the password of a new request, whatever it looks like: nothing typed is taken for a sealed value. */
    public static void sealNewPassword(TenantSecretStore secrets, Contact contact) {
        if (contact != null && contact.getPassword() != null) {
            contact.setPassword(sealPassword(secrets, contact.getPassword()));
        }
    }

    /**
     * Prepares the rewrite of a stored ticket. What differs from the stored one is text typed by the caller, so a changed
     * password is sealed even if it looks sealed already; the keys the platform writes stay those of the stored ticket.
     * {@code updated} may be the details of {@code stored} itself.
     */
    public static void sealUpdate(TenantSecretStore secrets, Ticket stored, SubscriptionDetails updated) {
        SubscriptionDetails before = stored.getDetails() instanceof SubscriptionDetails d ? d : null;
        Contact contact = updated.getContact();
        if (contact != null) {
            String kept = before == null || before.getContact() == null ? null : before.getContact().getPassword();
            if (Objects.equals(contact.getPassword(), kept)) {
                // Still in clear on a ticket from before sealing.
                sealPassword(secrets, contact);
            } else {
                sealNewPassword(secrets, contact);
            }
        }
        keepInternalKeys(before == null ? null : before.getPaymentMethod(), updated.getPaymentMethod());
    }

    /**
     * The keys the platform writes are taken from {@code stored}, never from the caller; {@code null} = a new request.
     * Without a declared mandate it wrote none: those that an earlier version let a caller store go.
     */
    public static void keepInternalKeys(PaymentMethod stored, PaymentMethod updated) {
        if (updated == null) {
            return;
        }
        Map<String, Object> kept = new HashMap<>();
        if (stored != null && stored.getDetails() instanceof SepaDetails && stored.getMetadata() != null) {
            kept.putAll(stored.getMetadata().any());
            kept.keySet().retainAll(INTERNAL_KEYS);
        }
        if (updated.getMetadata() != null) {
            updated.getMetadata().any().keySet().removeAll(INTERNAL_KEYS);
        }
        if (!kept.isEmpty()) {
            if (updated.getMetadata() == null) {
                updated.setMetadata(new Metadata());
            }
            kept.forEach(updated.getMetadata()::set);
        }
    }

    /** Seals in place the password of a stored ticket if it is still in clear; true if it had to seal. Never logged. */
    public static boolean sealPassword(TenantSecretStore secrets, Contact contact) {
        if (contact == null || contact.getPassword() == null || secrets.isSealed(contact.getPassword())) {
            return false;
        }
        contact.setPassword(sealPassword(secrets, contact.getPassword()));
        return true;
    }

    public static String sealPassword(TenantSecretStore secrets, String plaintext) {
        return secrets.seal(platform(), PASSWORD_SEAL_KEY, plaintext);
    }

    /** The password in clear; an unsealed value (ticket from before sealing) is returned as is. */
    public static String openPassword(TenantSecretStore secrets, String stored) {
        return stored == null ? null : secrets.open(platform(), PASSWORD_SEAL_KEY, stored);
    }

    /** The ticket as the API returns it: without secrets; the same object if there is nothing to remove. */
    public static Ticket forApi(Ticket ticket) {
        if (ticket == null || !(ticket.getDetails() instanceof SubscriptionDetails details)) {
            return ticket;
        }
        Contact contact = details.getContact();
        PaymentMethod source = details.getPaymentMethod();
        boolean password = contact != null && contact.getPassword() != null;
        boolean mandate = source != null && source.getMetadata() != null
                && INTERNAL_KEYS.stream().anyMatch(source.getMetadata().any()::containsKey);
        if (!password && !mandate) {
            return ticket;
        }

        SubscriptionDetails copy = new SubscriptionDetails();
        copy.setCompany(details.getCompany());
        copy.setSupportPlan(details.getSupportPlan());
        if (contact != null) {
            Contact shown = new Contact();
            shown.setFirstName(contact.getFirstName());
            shown.setLastName(contact.getLastName());
            shown.setEmail(contact.getEmail());
            shown.setPhone(contact.getPhone());
            // The password, sealed or not, never goes out.
            copy.setContact(shown);
        }
        copy.setPaymentMethod(mandate ? withoutMandateInternals(source) : source);

        Ticket view = new Ticket();
        view.setId(ticket.getId());
        view.setTenantId(ticket.getTenantId());
        view.setTitle(ticket.getTitle());
        view.setStatus(ticket.getStatus());
        view.setDescription(ticket.getDescription());
        view.setDetails(copy);
        view.setCreated(ticket.getCreated());
        view.setUpdated(ticket.getUpdated());
        return view;
    }

    private static PaymentMethod withoutMandateInternals(PaymentMethod source) {
        Metadata metadata = new Metadata();
        source.getMetadata().any().forEach((key, value) -> {
            if (!INTERNAL_KEYS.contains(key)) {
                metadata.set(key, value);
            }
        });
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setId(source.getId());
        paymentMethod.setProvider(source.getProvider());
        paymentMethod.setStatus(source.getStatus());
        paymentMethod.setFavorite(source.getFavorite());
        paymentMethod.setRemotePaymentMethodId(source.getRemotePaymentMethodId());
        paymentMethod.setDetails(source.getDetails());
        paymentMethod.setCreated(source.getCreated());
        paymentMethod.setUpdated(source.getUpdated());
        paymentMethod.setMetadata(metadata.hasUnknowProperties() ? metadata : null);
        return paymentMethod;
    }
}
