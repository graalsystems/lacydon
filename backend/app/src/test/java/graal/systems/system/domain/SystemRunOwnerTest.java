// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.SystemAuthentications;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The owner that the scheduler and the workflow runner set passes the REAL rule of
 * {@code createRunForJob} (and not a mock): on dev, on 2026-09-30, every due date failed with
 * {@code MISSING_OWNER} although the scheduler's unit tests were green.
 */
class SystemRunOwnerTest {

    @Test
    @DisplayName("the system identity, owner of a run it launches, is accepted by checkClientOwner")
    void systemOwner() {
        var systemIdentity = SystemAuthentications.system("energie-demo", "http://localhost:8089");
        assertThat(JobManager.<Object>checkClientOwner(systemIdentity, SystemAuthentications.SUBJECT)).isNull();
        assertThat(JobManager.<Object>checkClientOwner(systemIdentity, null)).as("without an owner: refused").isNotNull();
    }
}
