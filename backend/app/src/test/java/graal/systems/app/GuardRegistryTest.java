package graal.systems.app;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le registre des gardes BLOQUANTES du module {@code app} (C7). Il est lui-meme une garde : il
 * tourne dans l'execution {@code gardes} et echoue si l'une des classes ci-dessous perd
 * {@link Garde} — elle retomberait sans bruit dans l'execution par defaut, ou ses rouges sont
 * encore toleres (C9). Retirer une garde de cette liste est un choix a faire en revue, pas un
 * effet de bord.
 */
@Garde
class GuardRegistryTest {

    /** Par leur nom : les classes de test sont privees a leur paquet. */
    static final List<String> GUARDS = List.of(
            "graal.systems.app.architecture.ModularityTest",
            "graal.systems.app.architecture.HexagonalArchitectureTest",
            "graal.systems.app.context.GraalApplicationContextTest",
            "graal.systems.app.context.OpenApiContractCoverageTest",
            "graal.systems.app.context.FeatureFlagsContractTest");

    @Test
    @DisplayName("les cinq gardes C7 portent @Garde, donc tournent dans l'execution bloquante")
    void everyGuardIsTagged() {
        assertThat(GUARDS).allSatisfy(name -> {
            Class<?> guard;
            try {
                guard = Class.forName(name);
            } catch (ClassNotFoundException e) {
                throw new AssertionError("garde introuvable : " + name, e);
            }
            assertThat(guard.isAnnotationPresent(Garde.class)).as(name).isTrue();
        });
    }
}
