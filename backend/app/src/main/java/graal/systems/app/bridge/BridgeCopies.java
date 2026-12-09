package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Details;
import graal.systems.core.PaymentMethod;
import org.springframework.beans.BeanUtils;

/**
 * Copies des objets qu'un pont TRANSMET au domaine voisin.
 *
 * <h2>Pourquoi copier</h2>
 * <p>Par HTTP, l'appele recevait une copie : le corps de la requete etait serialise d'un cote,
 * deserialise de l'autre. Ce qu'il modifiait ensuite ne revenait jamais a l'appelant. En memoire,
 * c'est le MEME objet — et plusieurs gestionnaires cibles ecrivent dans ce qu'ils recoivent :</p>
 * <ul>
 *   <li>{@code UserManager.createUser} pose {@code id}, {@code created}, {@code updated}, puis
 *       remplace le mot de passe par des etoiles ;</li>
 *   <li>{@code PaymentMethodManager.createPaymentMethod} pose {@code id}, {@code favorite},
 *       {@code provider}, et ecrit {@code expire} et {@code amount} DANS les details d'essai ;</li>
 *   <li>{@code UsageManager.createUsage} pose {@code id} et {@code created}.</li>
 * </ul>
 * <p>Le deuxieme cas n'est pas theorique : le support passe le moyen de paiement du ticket
 * d'inscription, puis referme ce meme ticket et l'ecrit en base. Sans copie, le ticket serait
 * enregistre avec l'echeance et le montant de l'essai que la facturation vient d'y inscrire.</p>
 *
 * <p>Copie superficielle par les accesseurs ({@link BeanUtils#copyProperties}), plus une copie des
 * details d'un moyen de paiement, les seuls objets imbriques qu'un gestionnaire cible modifie.</p>
 */
final class BridgeCopies {

    private BridgeCopies() {
    }

    /** Copie superficielle d'un objet a constructeur sans argument ; {@code null} reste {@code null}. */
    static <T> T copy(T source) {
        if (source == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        T target = (T) BeanUtils.instantiateClass(source.getClass());
        BeanUtils.copyProperties(source, target);
        return target;
    }

    /** Copie d'un moyen de paiement, details compris. */
    static PaymentMethod copy(PaymentMethod source) {
        if (source == null) {
            return null;
        }
        PaymentMethod target = new PaymentMethod();
        BeanUtils.copyProperties(source, target);
        Details details = source.getDetails();
        target.setDetails(details == null ? null : copy(details));
        return target;
    }
}
