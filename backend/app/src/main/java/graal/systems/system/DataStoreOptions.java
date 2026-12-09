package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.Serializable;

/**
 * Les options propres au moteur d'un magasin géré (ADR 0120), discriminées par {@code engine} (comme le {@code type} des
 * options d'un entrepôt). Absentes à la création : celles par défaut du moteur.
 */
public abstract class DataStoreOptions implements Serializable {

    /** Le moteur que ces options décrivent ; doit être celui du magasin. */
    public abstract String engine();
}
