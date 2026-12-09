package graal.systems.core.adapter;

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

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;

/**
 * Le coffre des secrets d'un locataire (ADR 0015).
 *
 * <p>Un secret de locataire (identifiants S3 des buckets, secret du client {@code proxy}, secret
 * de l'« Application graal ») vit <strong>dans les metadonnees du locataire</strong>, sous une
 * forme scellee que ce port sait ouvrir. Le registre ouvre a la lecture, rescelle a l'ecriture ;
 * le domaine ne voit que du clair ; l'API ne voit ni l'un ni l'autre.</p>
 *
 * <p>Une implementation : {@code EncryptedMetadataTenantSecretStore} (AES-256-GCM, cle derivee de
 * {@code GRAAL_SECRETS_SALT_KEY} par HKDF avec l'identifiant du locataire en contexte, la valeur
 * scellee EST la metadonnee), derriere {@code RoutingTenantSecretStore}. Le {@code VaultTenantSecretStore}
 * herite (Vault designe par les metadonnees {@code vault-endpoint}) est retire le 2026-10-27 : le coffre
 * EXTERNE d'un locataire (ADR 0095) ne prend que les valeurs de ses secrets {@code /secrets}
 * ({@code TenantSecretValues}, contexte system) ; ce que ce port scelle reste en base.</p>
 *
 * <p>Pourquoi un port et pas Infisical : {@code graal-api} n'a aucun droit d'ecriture dans le
 * coffre de la plateforme, et lui en donner un pour v1 est une decision qui n'a pas ete prise
 * (docs/handoff/J2.md §4bis).</p>
 */
public interface TenantSecretStore {

    /**
     * Scelle {@code plaintext} pour la cle {@code key} du locataire, et rend <strong>ce qu'il faut
     * ecrire dans la metadonnee</strong> a la place du clair.
     */
    String seal(Tenant tenant, String key, String plaintext);

    /**
     * Rend le clair d'une valeur lue dans les metadonnees. Une valeur que ce magasin ne reconnait
     * pas comme scellee est rendue telle quelle : c'est une metadonnee ordinaire.
     */
    String open(Tenant tenant, String key, String stored);

    /** Vrai si {@code stored} porte la marque de ce magasin. */
    boolean isSealed(String stored);

    /**
     * Rotation de la racine (ADR 0039, 2026-10-10) : vrai si {@code stored} est scellee par ce magasin
     * sous une racine ou un format qui n'est plus le courant. Defaut : jamais (magasin externe).
     */
    default boolean needsResealing(String stored) {
        return false;
    }

    /** La valeur rescellee sous la racine courante (re-enveloppement), ou telle quelle si rien a faire. */
    default String reseal(Tenant tenant, String key, String stored) {
        return stored;
    }

    /** L'identifiant de racine d'une valeur scellee ({@code v1} pour l'ancien format), {@code null} sinon. */
    default String keyIdOf(String stored) {
        return null;
    }

    /** Oublie le secret dans un magasin externe. Sans effet quand la valeur scellee vit en base. */
    default void forget(Tenant tenant, String key) {
    }

    /**
     * Scelle {@code plaintext} et le range dans les metadonnees du locataire, en marquant la cle
     * comme secrete ({@link Metadata#markSecret}) : c'est ce marquage que l'API lit pour ne pas
     * la rendre.
     */
    default void sealInto(Tenant tenant, String key, String plaintext) {
        if (tenant.getMetadata() == null) {
            tenant.setMetadata(new Metadata());
        }
        tenant.getMetadata().set(key, seal(tenant, key, plaintext));
        tenant.getMetadata().markSecret(key);
    }
}
