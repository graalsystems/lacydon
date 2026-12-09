package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;

/**
 * Le résultat de {@code POST …/connections/{id}/test} : joignable ou non, en combien de temps, et ce
 * que le serveur a dit de lui (produit, version). Un échec n'est PAS une erreur HTTP : c'est un
 * résultat ({@code ok = false}) au message FIXE, sans le texte brut du pilote (adresses, existence
 * d'un service).
 */
@Data
public class ConnectionTestResult implements Serializable {
    private boolean ok;
    private long latencyMs;
    private String message;
    /** Produit et version annoncés par le serveur (« PostgreSQL 16.4 », « OpenSSH_9.6 »…). */
    private String server;
    /**
     * SFTP : l'empreinte de la clé d'hôte OBSERVÉE. Sans empreinte épinglée, le test s'arrête là, AVANT
     * toute authentification : le mot de passe ne part jamais vers un hôte que personne n'a reconnu.
     */
    private String hostKey;
}
