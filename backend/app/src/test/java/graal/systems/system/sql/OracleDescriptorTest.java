package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.OracleOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A TNS connect descriptor is a language of its own, which the driver reads wherever a URL goes on: nothing a user
 * declares may carry it (ADR 0141). And the destination rule applied to each host the driver asks for.
 */
class OracleDescriptorTest {

    private static final ExternalJdbc.Resolver PUBLIC = name -> new InetAddress[]{InetAddress.getByName("203.0.113.7")};

    private static final String[] DATABASES = {
            "svc)(ADDRESS=(PROTOCOL=tcp)(HOST=evil)(PORT=1521))", "svc?ssl_server_dn_match=false",
            "svc;x", "svc&x=1", "svc/dedicated", "svc:shared", "svc@evil", "svc x", "svc\n", "(DESCRIPTION=",
            "svc,evil", "svc%29", "svc\"", "svc'", "svc=1", "svc#", "svc\\x"};

    private static final String[] HOSTS = {
            "db)(HOST=evil", "db.example?ssl_server_dn_match=false", "db.example:1521/x", "db.example;x",
            "a.example,b.example", "tcp://db.example", "user@db.example", "db.example/x", "(DESCRIPTION=",
            "db example", "[::1])(x="};

    @Test
    @DisplayName("a service name that would change the descriptor is refused, by the server and in a job URL")
    void serviceName() {
        for (String database : DATABASES) {
            assertInvalid(options("db.example", database));
            assertThatThrownBy(() -> OracleOptions.jobJdbcUrl("db.example", 2484, database, "verify"))
                    .as(database).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("a host that would change the descriptor is refused, by the server and in a job URL")
    void host() {
        for (String host : HOSTS) {
            assertInvalid(options(host, "svc"));
            assertThatThrownBy(() -> OracleOptions.jobJdbcUrl(host, 2484, "svc", "verify"))
                    .as(host).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("an IPv6 host is bracketed once")
    void ipv6() {
        assertThat(OracleOptions.jobJdbcUrl("2001:db8::1", 2484, "svc", "verify"))
                .isEqualTo("jdbc:oracle:thin:@tcps://[2001:db8::1]:2484/svc?ssl_server_dn_match=true");
        assertThat(OracleOptions.jobJdbcUrl("[2001:db8::1]", 1521, "svc", null))
                .isEqualTo("jdbc:oracle:thin:@//[2001:db8::1]:1521/svc");
    }

    @Test
    @DisplayName("an ssl_mode nobody knows is encrypted and verified in a job URL, never clear")
    void unknownModeFailsClosed() {
        assertThat(OracleOptions.jobJdbcUrl("db.example", 2484, "svc", "preferred"))
                .startsWith("jdbc:oracle:thin:@tcps://").endsWith("ssl_server_dn_match=true");
    }

    @Test
    @DisplayName("each host the driver asks for passes the destination rule, resolved once")
    void everyDialedHost() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        InetAddress[] out = OracleTransport.checked("db.example", name -> {
            resolutions.incrementAndGet();
            return PUBLIC.resolve(name);
        }, DestinationPolicy.STRICT);
        assertThat(out).extracting(InetAddress::getHostAddress).containsExactly("203.0.113.7");
        assertThat(resolutions).hasValue(1);
        for (String internal : new String[]{"127.0.0.1", "10.0.0.5", "169.254.169.254"}) {
            assertThatThrownBy(() -> OracleTransport.checked(internal, InetAddress::getAllByName, DestinationPolicy.STRICT))
                    .as(internal).isInstanceOf(UnknownHostException.class);
        }
        assertThatThrownBy(() -> OracleTransport.checked("kubernetes.default.svc", PUBLIC, DestinationPolicy.STRICT))
                .isInstanceOf(UnknownHostException.class);
    }

    private static void assertInvalid(OracleOptions options) {
        assertThatThrownBy(() -> ExternalJdbc.url(options, PUBLIC))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_INVALID"));
    }

    private static OracleOptions options(String host, String database) {
        OracleOptions o = new OracleOptions();
        o.setHost(host);
        o.setPort(2484);
        o.setDatabase(database);
        o.setSslMode("verify");
        return o;
    }
}
