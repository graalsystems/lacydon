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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code address} of an {@code http} connection (2026-10-27): a literal IP, never a name or a reserved address; and {@code host}. */
class DataConnectionAddressTest {

    private static DataConnection http(String baseUrl, String address) {
        DataConnection c = new DataConnection();
        c.setName("om");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl(baseUrl);
        c.setAddress(address);
        return c;
    }

    @Test
    @DisplayName("literal IPv4 and IPv6 accepted and normalized; empty = no pinning")
    void literalAddressesAreKept() {
        assertThat(DataConnections.validate(http("https://catalog.shared.operator.com", " 10.0.240.3 ")).getAddress()).isEqualTo("10.0.240.3");
        assertThat(DataConnections.validate(http("https://catalog.shared.operator.com", "2001:db8::1")).getAddress()).isEqualTo("2001:db8:0:0:0:0:0:1");
        assertThat(DataConnections.validate(http("https://catalog.shared.operator.com", " ")).getAddress()).isNull();
    }

    @Test
    @DisplayName("a name, a reserved address, or a base_url that is already an IP or a cluster service: 400 CONNECTION_INVALID")
    void otherAddressesAreRefused() {
        for (String address : List.of("catalog.local", "127.0.0.1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "::1", "010.1.1.1", "10.0.0.256")) {
            assertThatThrownBy(() -> DataConnections.validate(http("https://catalog.shared.operator.com", address)))
                    .as(address).isInstanceOfSatisfying(InternalException.class,
                            e -> assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID"));
        }
        for (String baseUrl : List.of("https://10.0.0.5", "http://om.client360.svc:8585")) {
            assertThatThrownBy(() -> DataConnections.validate(http(baseUrl, "10.0.240.3"))).as(baseUrl).isInstanceOf(InternalException.class);
        }
    }

    private static DataConnection postgres(String host) {
        DataConnection c = new DataConnection();
        c.setName("pg");
        c.setType(DataConnection.POSTGRESQL);
        c.setHost(host);
        c.setPort(5432);
        c.setDatabase("d");
        c.setUsername("u");
        c.setSecretId("s");
        return c;
    }

    @Test
    @DisplayName("a host typed with its port is refused when it is saved, even when its letters could be those of an IPv6")
    void hostWithItsPort() {
        for (String host : List.of("db:5432", "cafe:3306", "10.0.240.3:5432", "db.example.com:5432", ":5432", "db:")) {
            assertThatThrownBy(() -> DataConnections.validate(postgres(host))).as(host)
                    .isInstanceOfSatisfying(InternalException.class,
                            e -> assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID"));
        }
        for (String host : List.of("db", "db.example.com", "10.0.240.3", "2001:db8::1", "::ffff:10.0.240.3")) {
            assertThat(DataConnections.validate(postgres(host)).getHost()).isEqualTo(host);
        }
    }

    @Test
    @DisplayName("a connection that is not http loses its address")
    void addressIsClearedForOtherTypes() {
        DataConnection c = postgres("db.example.com");
        c.setAddress("10.0.0.1");
        DataConnections.validate(c);
        assertThat(c.getAddress()).isNull();
    }
}
