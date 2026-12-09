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

/** {@code address} d'une connexion {@code http} (2026-10-27) : une IP littérale, jamais un nom ni une adresse réservée. */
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
    @DisplayName("IPv4 et IPv6 littérales acceptées et normalisées ; vide = pas d'épinglage")
    void literalAddressesAreKept() {
        assertThat(DataConnections.validate(http("https://catalog.shared.operateur.com", " 10.0.240.3 ")).getAddress()).isEqualTo("10.0.240.3");
        assertThat(DataConnections.validate(http("https://catalog.shared.operateur.com", "2001:db8::1")).getAddress()).isEqualTo("2001:db8:0:0:0:0:0:1");
        assertThat(DataConnections.validate(http("https://catalog.shared.operateur.com", " ")).getAddress()).isNull();
    }

    @Test
    @DisplayName("un nom, une adresse réservée, ou un base_url déjà IP ou service du cluster : 400 CONNECTION_INVALID")
    void otherAddressesAreRefused() {
        for (String address : List.of("catalog.local", "127.0.0.1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "::1", "010.1.1.1", "10.0.0.256")) {
            assertThatThrownBy(() -> DataConnections.validate(http("https://catalog.shared.operateur.com", address)))
                    .as(address).isInstanceOfSatisfying(InternalException.class,
                            e -> assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID"));
        }
        for (String baseUrl : List.of("https://10.0.0.5", "http://om.client360.svc:8585")) {
            assertThatThrownBy(() -> DataConnections.validate(http(baseUrl, "10.0.240.3"))).as(baseUrl).isInstanceOf(InternalException.class);
        }
    }

    @Test
    @DisplayName("une connexion qui n'est pas http perd son adresse")
    void addressIsClearedForOtherTypes() {
        DataConnection c = new DataConnection();
        c.setName("pg");
        c.setType(DataConnection.POSTGRESQL);
        c.setHost("db.example.com");
        c.setPort(5432);
        c.setDatabase("d");
        c.setUsername("u");
        c.setSecretId("s");
        c.setAddress("10.0.0.1");
        DataConnections.validate(c);
        assertThat(c.getAddress()).isNull();
    }
}
