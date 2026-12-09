// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.SystemAuthentications;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le propriétaire que posent le planificateur et le runner de workflows passe la VRAIE règle de
 * {@code createRunForJob} (et pas un mock) : sur dev, le 2026-09-30, chaque échéance tombait en
 * {@code MISSING_OWNER} alors que les tests unitaires du planificateur étaient verts.
 */
class SystemRunOwnerTest {

    @Test
    @DisplayName("l'identité système, propriétaire d'un run qu'elle lance, est acceptée par checkClientOwner")
    void proprietaireSysteme() {
        var systeme = SystemAuthentications.system("energie-demo", "http://localhost:8089");
        assertThat(JobManager.<Object>checkClientOwner(systeme, SystemAuthentications.SUBJECT)).isNull();
        assertThat(JobManager.<Object>checkClientOwner(systeme, null)).as("sans propriétaire : refusé").isNotNull();
    }
}
