package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Un run terminé de la fenêtre des statistiques (lot L5, 2026-10-21) : échoué ou non, et sa durée (création →
 * dernière mise à jour). Dans le modèle, pas dans le domaine : le port {@code SlaRepositoryAdapter} le rend, et un
 * port ne dépend pas du domaine ({@code HexagonalArchitectureTest}).
 */
public record FinishedRun(boolean failed, double seconds) {
}
