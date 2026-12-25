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
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** An Oracle data connection: {@code ssl_mode} like the other databases (ADR 0141), no descriptor slipped in. */
class DataConnectionOracleTest {

    @Test
    @DisplayName("disable, require and verify are accepted")
    void modes() {
        for (String mode : new String[]{"disable", "require", "verify"}) {
            DataConnection c = connection("db.example", "svc");
            c.setSslMode(mode);
            assertThat(DataConnections.validate(c).getSslMode()).isEqualTo(mode);
        }
    }

    @Test
    @DisplayName("a host or a service name that would change the connect descriptor is refused")
    void descriptor() {
        for (String host : new String[]{"db)(HOST=evil", "db.example?x=1", "db.example/x", "(DESCRIPTION="}) {
            assertThatThrownBy(() -> DataConnections.validate(connection(host, "svc")))
                    .as(host).isInstanceOf(InternalException.class);
        }
        for (String database : new String[]{"svc)(ADDRESS=(PROTOCOL=tcp))", "svc?ssl_server_dn_match=false", "svc;x"}) {
            assertThatThrownBy(() -> DataConnections.validate(connection("db.example", database)))
                    .as(database).isInstanceOf(InternalException.class);
        }
    }

    private static DataConnection connection(String host, String database) {
        DataConnection c = new DataConnection();
        c.setName("ora");
        c.setType(DataConnection.ORACLE);
        c.setHost(host);
        c.setPort(2484);
        c.setDatabase(database);
        c.setUsername("reader");
        c.setSecretId("secret-ora");
        return c;
    }
}
