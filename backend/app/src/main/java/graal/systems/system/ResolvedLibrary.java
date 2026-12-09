package graal.systems.system;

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

import lombok.Data;

import java.io.Serializable;

@Data
public class ResolvedLibrary implements Serializable {
    private Library library;
    private String name;
    /**
     * Bibliothèque fichier : la clé de l'objet telle que le STOCKAGE de la plateforme l'a confirmée (métadonnées lues
     * dans le bucket des bibliothèques du locataire), jamais la chaîne du job. Seule source de la portée STS (ADR 0101).
     */
    private String storageKey;
}
