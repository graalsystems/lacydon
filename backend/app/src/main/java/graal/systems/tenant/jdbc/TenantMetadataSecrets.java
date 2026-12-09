package graal.systems.tenant.jdbc;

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
import graal.systems.core.adapter.TenantSecretStore;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ce que le registre fait des secrets a la frontiere de la base (ADR 0015), isole du R2DBC pour
 * etre prouve sans base.
 *
 * <ul>
 *   <li>{@link #open} — a la LECTURE : chaque valeur scellee est ouverte et sa cle marquee
 *       secrete ; le domaine recoit du clair, l'API saura quoi ne pas rendre.</li>
 *   <li>{@link #forStorage} — a l'ECRITURE : une copie ou chaque cle secrete est scellee si elle
 *       ne l'est pas deja. « Secrete » = marquee sur l'objet, scellee dans la ligne courante, OU
 *       nommee comme un secret ({@link #SECRET_SUFFIXES}) :
 *       le marquage ne survit pas a l'aller-retour JSON d'un {@code PATCH}, la base, si. Sans ce
 *       second critere, un {@code PATCH /tenants/{id}} reecrivait EN CLAIR ce que la lecture avait
 *       ouvert — c'etait deja vrai du legacy avec Vault.</li>
 * </ul>
 */
final class TenantMetadataSecrets {

    private final TenantSecretStore store;

    TenantMetadataSecrets(TenantSecretStore store) {
        this.store = store;
    }

    /** Metadonnees ouvertes : valeurs scellees dechiffrees et marquees, valeurs nulles ecartees. */
    Metadata open(Tenant tenant, Metadata stored) {
        Metadata opened = new Metadata();
        if (stored == null) {
            return opened;
        }
        for (Map.Entry<String, Object> entry : stored.any().entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof String s && this.store.isSealed(s)) {
                opened.set(entry.getKey(), this.store.open(tenant, entry.getKey(), s));
                opened.markSecret(entry.getKey());
            } else {
                opened.set(entry.getKey(), value);
                if (isSecretByName(entry.getKey())) {
                    // une ligne d'avant le scellement par nom : caviardee des maintenant, scellee
                    // a la prochaine ecriture
                    opened.markSecret(entry.getKey());
                }
            }
        }
        return opened;
    }

    /**
     * Suffixes d'une cle de metadonnees SECRETE par son nom (2026-10-03). Avant, seule une cle deja
     * scellee ou marquee l'etait : une cle NOUVELLE ({@code registry-password},
     * {@code notification-mail-password}, {@code vault-token}… ajoutee par {@code PATCH} ou a la
     * creation) partait EN CLAIR en base.
     */
    static final List<String> SECRET_SUFFIXES = graal.systems.core.SecretMetadataKeys.SECRET_SUFFIXES;

    /** La règle est partagée avec les métadonnées d'une infrastructure (2026-10-30) : {@link graal.systems.core.SecretMetadataKeys}. */
    static boolean isSecretByName(String key) {
        return graal.systems.core.SecretMetadataKeys.isSecretByName(key);
    }

    /** Les cles dont la valeur est scellee, telles que la base les porte. */
    Set<String> sealedKeys(Metadata stored) {
        Set<String> keys = new LinkedHashSet<>();
        if (stored == null) {
            return keys;
        }
        for (Map.Entry<String, Object> entry : stored.any().entrySet()) {
            if (entry.getValue() instanceof String s && this.store.isSealed(s)) {
                keys.add(entry.getKey());
            }
        }
        return keys;
    }

    /**
     * La copie a ecrire en base. L'objet du locataire n'est pas modifie, sauf son marquage : les
     * cles rescellees y sont marquees secretes, pour que ce qui est rendu apres l'ecriture soit
     * caviarde comme ce qui est lu.
     */
    Metadata forStorage(Tenant tenant, Set<String> previouslySealed) {
        Metadata copy = new Metadata();
        Metadata current = tenant.getMetadata();
        if (current == null) {
            return copy;
        }
        Set<String> secret = new LinkedHashSet<>(previouslySealed);
        secret.addAll(current.secretKeys());
        for (Map.Entry<String, Object> entry : current.any().entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value != null && (secret.contains(key) || isSecretByName(key))) {
                String text = value.toString();
                copy.set(key, this.store.isSealed(text) ? text : this.store.seal(tenant, key, text));
                copy.markSecret(key);
                current.markSecret(key);
            } else {
                copy.set(key, value);
            }
        }
        return copy;
    }
}
