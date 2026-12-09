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
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;

import java.util.List;

/**
 * Ce qu'une demande d'abonnement ({@code POST /tickets}, souvent anonyme) garde de SECRET dans son ticket
 * jusqu'à la création du locataire (2026-10-19) :
 * <ul>
 *   <li>le <b>mot de passe</b> du contact, futur administrateur du locataire : SCELLÉ sous le coffre de la
 *       plateforme (ADR 0015) dès la création du ticket, et à toute réécriture ; jamais en clair dans le
 *       ticket persisté. Descellé par {@code ActionManager} pour le seul appel qui crée l'utilisateur,
 *       puis retiré du ticket avant que sa fermeture ne soit écrite ;</li>
 *   <li>pour un prélèvement SEPA déclaré : l'IBAN scellé et la preuve du consentement (métadonnées du
 *       moyen de paiement, {@code SignupSepaMandate}).</li>
 * </ul>
 * <p>Rien de tout cela ne sort par l'API : {@link #forApi} rend une copie du ticket sans mot de passe
 * (scellé ou non), sans scellé d'IBAN et sans preuve — seul l'IBAN masqué reste. L'objet du domaine n'est
 * pas touché (un PATCH relit le ticket stocké, scellés compris).</p>
 */
public final class SubscriptionTicketSecrets {

    public static final String SEALED_IBAN = "sepa_sealed_iban";
    public static final String SIGNED_IP = "sepa_signed_ip";
    public static final String SIGNED_USER_AGENT = "sepa_signed_user_agent";
    static final List<String> INTERNAL_KEYS = List.of(SEALED_IBAN, SIGNED_IP, SIGNED_USER_AGENT);

    /** Clé du scellé du mot de passe : la même au scellement et à l'ouverture. */
    public static final String PASSWORD_SEAL_KEY = "subscription:contact:password";

    private SubscriptionTicketSecrets() {
    }

    /** Le coffre de la plateforme, sans métadonnées : toujours le magasin chiffré en base (jamais Vault). */
    public static Tenant platform() {
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        return tenant;
    }

    /** Scelle en place un mot de passe encore en clair ; vrai s'il a fallu sceller. Jamais journalisé. */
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

    /** Le mot de passe en clair ; une valeur non scellée (ticket d'avant le scellement) est rendue telle quelle. */
    public static String openPassword(TenantSecretStore secrets, String stored) {
        return stored == null ? null : secrets.open(platform(), PASSWORD_SEAL_KEY, stored);
    }

    /** Le ticket tel que l'API le rend : sans secret ; le même objet s'il n'y a rien à retirer. */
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
            // Le mot de passe, scellé ou non, ne sort jamais.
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
