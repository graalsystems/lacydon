package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Error;

/**
 * Une ressource du volet social introuvable DANS LE LOCATAIRE de l'appelant (activité, commentaire,
 * réaction, abonnement, ou la ressource suivie elle-même) : le handler la rend en 404 avec son
 * {@link Error} nommé. Distincte d'une {@code InternalException}, que le gestionnaire commun rend en 400.
 */
public class SocialNotFoundException extends RuntimeException {

    private final transient Error error;

    public SocialNotFoundException(Error error) {
        super(error.getMessage());
        this.error = error;
    }

    public Error getError() {
        return this.error;
    }
}
