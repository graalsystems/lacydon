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
import oracle.jdbc.pool.OracleDataSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Opens an Oracle connection through the driver's connection builder rather than {@code DriverManager} (ADR 0141).
 *
 * <p><b>A redirect is followed here, not by the driver.</b> An Oracle listener may send a client to another address (a
 * cluster does), in words the driver obeys to the letter. graal-api does not choose the listener: it only takes the
 * address from it ({@link OracleAttempt}), applies the destination rule to it as to a declared host, and dials it
 * with the same words as the first one. The protocol stays the same, {@link #REDIRECTS} times at most.</p>
 *
 * <p>The builder's <b>asynchronous</b> path is the one that asks for the address of each host; it also connects over
 * TCP or TLS and nothing else, where the other one can go through a proxy or start a local program. The addresses of
 * a name are tried here one after the other, those that were checked and {@link #ADDRESSES} at most, and the whole of
 * it has {@link #LIMIT}. That path leaves sockets behind when it fails: {@link OracleSockets} closes them.</p>
 *
 * <p>The TLS context is always given, so the driver reads no wallet: {@code verify}, the JVM's trust store;
 * {@code ssl_mode=require}, any certificate (the driver has no property for it). Nothing is written to disk.</p>
 */
final class OracleTransport {

    /** From the first packet to the open session, redirects included: the login limit of the other databases. */
    static final Duration LIMIT = Duration.ofSeconds(30);

    /** A cluster sends to a node, which may send to one of its processes. */
    static final int REDIRECTS = 3;

    /** Of one name. That of a cluster has three; a name can have thousands, and each is a connection. */
    static final int ADDRESSES = 8;

    private OracleTransport() {
    }

    /** Protocol, host and port, service (with what may follow it): the only form of address there is here. */
    private record Address(boolean tls, String host, int port, String service) {

        private static final Pattern URL = Pattern.compile("jdbc:oracle:thin:@(tcps:)?//(\\[[^]]+]|[^/:]+):(\\d{1,5})/(.+)");

        static Address of(String url) throws SQLException {
            Matcher m = URL.matcher(url);
            if (!m.matches()) {
                throw new SQLException("an Oracle address is jdbc:oracle:thin:@[tcps:]//host:port/service");
            }
            return new Address(m.group(1) != null, m.group(2), Integer.parseInt(m.group(3)), m.group(4));
        }

        String url() {
            return "jdbc:oracle:thin:@" + (this.tls ? "tcps:" : "") + "//" + this.host + ":" + this.port + "/" + this.service;
        }

        /** The same words, at the place a listener designates. */
        Address at(OracleAttempt.Place place) throws SQLException {
            if (!(this.tls ? "tcps" : "tcp").equalsIgnoreCase(place.protocol())) {
                throw new SQLException("redirected to another protocol");
            }
            if (place.port() < 1 || place.port() > 65535) {
                throw new SQLException("redirected to an invalid port");
            }
            String host = place.host().indexOf(':') < 0 ? place.host() : "[" + place.host() + "]";
            return new Address(this.tls, host, place.port(), this.service);
        }

        /** Where to go for this host: the destination rule is the same for a declared one and for a listener's. */
        List<InetAddress> addresses(DestinationPolicy.Resolver resolver, DestinationPolicy policy) throws SQLException {
            try {
                return Stream.of(policy.addresses(this.host, resolver)).distinct().limit(ADDRESSES).toList();
            } catch (UnknownHostException e) {
                // The operator reads this in the log: which node of a cluster to open. The text is a listener's.
                String said = this.host.substring(0, Math.min(this.host.length(), 253)).replaceAll("[^A-Za-z0-9.:\\[\\]-]", "?");
                throw new SQLException(said + ": " + e.getMessage(), "08001", e);
            }
        }
    }

    static Connection open(String url, Properties properties, DestinationPolicy.Resolver resolver,
                           DestinationPolicy policy, boolean trustAnyCertificate) throws SQLException {
        return open(url, properties, resolver, policy, trustAnyCertificate, LIMIT);
    }

    static Connection open(String url, Properties properties, DestinationPolicy.Resolver resolver,
                           DestinationPolicy policy, boolean trustAnyCertificate, Duration limit) throws SQLException {
        long end = System.nanoTime() + limit.toNanos();
        Address address = Address.of(url);
        for (int redirects = 0; redirects <= REDIRECTS; redirects++) {
            OracleAttempt.Place next = null;
            SQLException failure = null;
            for (InetAddress one : address.addresses(resolver, policy)) {
                Duration left = Duration.ofNanos(end - System.nanoTime());
                if (left.toMillis() < 1000) {
                    break;
                }
                OracleAttempt attempt = new OracleAttempt(one);
                try {
                    Connection connection = dial(address.url(), properties, attempt, trustAnyCertificate, left);
                    if (connection != null) {
                        return connection;
                    }
                    next = attempt.redirect();
                    break;
                } catch (SQLException e) {
                    failure = e;
                    if (!anotherAddressMayAnswer(e)) {
                        break;
                    }
                }
            }
            if (next == null) {
                throw failure != null ? failure : new SQLTimeoutException("no time left to connect");
            }
            address = address.at(next);
        }
        throw new SQLException("redirected more than " + REDIRECTS + " times");
    }

    /** The network or the listener said no (08, 66), not the database: a refused password is not tried elsewhere. */
    private static boolean anotherAddressMayAnswer(SQLException e) {
        return e.getSQLState() != null && (e.getSQLState().startsWith("08") || e.getSQLState().startsWith("66"));
    }

    private static Connection dial(String url, Properties properties, OracleAttempt attempt, boolean trustAnyCertificate,
                                   Duration limit) throws SQLException {
        OracleDataSource source = new OracleDataSource();
        source.setURL(url);
        source.setConnectionProperties(properties);
        source.setLoginTimeout((int) limit.toSeconds());
        return attempt.connection(source.createConnectionBuilder()
                .user(properties.getProperty("user"))
                .password(properties.getProperty("password"))
                .hostnameResolver(attempt)
                .traceEventListener(attempt)
                .executorOracle(attempt)
                .sslContext(tls(trustAnyCertificate))
                .buildAsyncOracle(), limit.plusSeconds(5));
    }

    /**
     * The JVM's trust store, or any certificate for {@code require}: encrypted, the certificate of the server is not
     * looked at, like the other databases.
     */
    private static SSLContext tls(boolean trustAnyCertificate) throws SQLException {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustAnyCertificate ? new TrustManager[]{new AnyCertificate()} : null, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new SQLException("TLS context unavailable", e);
        }
    }

    private static final class AnyCertificate extends X509ExtendedTrustManager {
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // Accepted on purpose: ssl_mode=require asks for encryption, not for authentication.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            // Same rule.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // Same rule.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            throw new UnsupportedOperationException("client side only");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
            throw new UnsupportedOperationException("client side only");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            throw new UnsupportedOperationException("client side only");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
