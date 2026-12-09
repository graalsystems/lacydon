package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.SqoopOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Un job {@code apachesqoop} à la création : connexion du projet OU {@code --connect}, jamais les deux. */
class JobManagerSqoopTest {

    private static SqoopOptions sqoop(String command, String passwordEnv, String connectionId) {
        SqoopOptions o = new SqoopOptions();
        o.setCommand(command);
        o.setPasswordEnv(passwordEnv);
        o.setConnectionId(connectionId);
        return o;
    }

    @Test
    @DisplayName("syntaxe d'origine (--connect + password_env) et connexion seule : acceptées")
    void accepted() {
        assertThatCode(() -> JobManager.checkJvmFamily(Map.of(),
                sqoop("import --connect jdbc:postgresql://h/d --username u --table t --target-dir s3a://b/t", "DB_PASSWORD", null)))
                .doesNotThrowAnyException();
        assertThatCode(() -> JobManager.checkJvmFamily(Map.of(),
                sqoop("import --table t --hive-import --hive-table demo.t", null, "cnx-1"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("connexion + --connect, --username ou password_env : 400 ; ni connexion ni --connect : 400")
    void refused() {
        for (SqoopOptions o : new SqoopOptions[]{
                sqoop("import --connect jdbc:postgresql://h/d --table t", null, "cnx-1"),
                sqoop("import --username u --table t", null, "cnx-1"),
                sqoop("import --table t", "DB_PASSWORD", "cnx-1"),
                sqoop("import --table t", null, "cnx 1; x"),
                sqoop("import --table t --target-dir s3a://b/t", null, null)}) {
            assertThatThrownBy(() -> JobManager.checkJvmFamily(Map.of(), o)).as(o.getCommand()).isInstanceOf(InternalException.class);
        }
    }
}
