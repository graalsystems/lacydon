package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mariadb.MariaDBContainer;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A MariaDB or MySQL server may announce a REDIRECTION ({@code redirect_url}, MariaDB 11.3+) to the driver: graal-api
 * stays on the host it checked. A real server announces one that points at a port which counts who comes. It does so
 * when the session variable changes; a server that is not what it says may do it at any answer, the login included.
 *
 * <p>Docker required; skipped where the published ports cannot be reached through a non-loopback address.</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class MariaDbRedirectContainerTest {

    @Container
    static final MariaDBContainer DB = new MariaDBContainer("mariadb:11.4");

    private static final String HOST = hostAddress();

    @Test
    @DisplayName("the server announces a redirection: graal-api never dials it, whatever ssl_mode says")
    void redirectionIsNotFollowed() throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(HOST, DB.getMappedPort(3306)), 3_000);
        } catch (IOException e) {
            Assumptions.abort("the container is unreachable through " + HOST + ": " + e.getMessage());
        }
        AtomicInteger visits = new AtomicInteger();
        try (ServerSocket trap = new ServerSocket(0, 50, InetAddress.getByName(HOST))) {
            Thread.ofVirtual().start(() -> {
                while (!trap.isClosed()) {
                    try (Socket visitor = trap.accept()) {
                        visits.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            String redirect = "set @@session.redirect_url='mariadb://" + HOST + ":" + trap.getLocalPort() + "'";

            StringBuilder outcome = new StringBuilder();
            for (ExternalDataWarehouseOptions options : new ExternalDataWarehouseOptions[]{new MariaDBOptions(), new MySQLOptions()}) {
                for (String mode : new String[]{null, "disable", "require", "verify"}) {
                    int before = visits.get();
                    String result = open(options, mode, redirect);
                    Thread.sleep(200); // the trap counts in its own thread
                    outcome.append(options.getClass().getSimpleName()).append(' ').append(mode).append(": ")
                            .append(result).append(", visits ").append(visits.get() - before).append('\n');
                }
            }
            assertThat(visits).as(outcome.toString()).hasValue(0);
            assertThat(outcome.toString()).doesNotContain("failed");
        }
    }

    /** Opens as graal-api does, then has the SERVER announce a redirection on that connection. */
    private static String open(ExternalDataWarehouseOptions options, String mode, String redirect) {
        options.setHost(HOST);
        options.setPort(DB.getMappedPort(3306));
        options.setDatabase(DB.getDatabaseName());
        options.setSslMode(mode);
        ExternalJdbc.Resolver resolver = name -> new InetAddress[]{InetAddress.getByName(name)};
        try (Connection c = ExternalJdbc.connect("dw-1", options, DB.getUsername(), DB.getPassword(), resolver,
                ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(HOST + "/32"));
             Statement s = c.createStatement()) {
            s.execute(redirect);
            try (ResultSet rs = s.executeQuery("select 1")) {
                return rs.next() ? "connected" : "failed";
            }
        } catch (Exception e) {
            return "failed " + e.getClass().getSimpleName();
        }
    }

    private static String hostAddress() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("no private IPv4 address on this workstation");
    }
}
