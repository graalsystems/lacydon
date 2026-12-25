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
import java.util.Properties;

/**
 * Opens an Oracle connection through the driver's connection builder rather than {@code DriverManager}, which can
 * carry neither of the two things needed here (ADR 0141):
 * <ul>
 *   <li>a <b>resolver</b> the driver asks for EVERY host it is about to dial. An Oracle listener may answer with a
 *       redirect to another address: the destination rule that was applied to the declared host applies to that one
 *       too, and the driver connects to the addresses that were checked;</li>
 *   <li>for {@code ssl_mode=require}, a TLS context that accepts any certificate (the driver has no property for
 *       it). {@code verify} sets no context: the driver's own, on the JVM's trust store.</li>
 * </ul>
 * Nothing is written to disk: no wallet, no key store.
 */
final class OracleTransport {

    private OracleTransport() {
    }

    static Connection open(String url, Properties properties, DestinationPolicy.Resolver resolver,
                           DestinationPolicy policy, boolean trustAnyCertificate) throws SQLException {
        OracleDataSource source = new OracleDataSource();
        source.setURL(url);
        source.setConnectionProperties(properties);
        var builder = source.createConnectionBuilder()
                .user(properties.getProperty("user"))
                .password(properties.getProperty("password"))
                .hostnameResolver(host -> checked(host, resolver, policy));
        if (trustAnyCertificate) {
            builder.sslContext(unverified());
        }
        return builder.build();
    }

    /**
     * The addresses of a host the driver wants to dial, resolved ONCE: those that pass the destination rule are
     * those it connects to.
     */
    static InetAddress[] checked(String host, DestinationPolicy.Resolver resolver, DestinationPolicy policy)
            throws UnknownHostException {
        InetAddress[] addresses = resolver.resolve(host);
        try {
            policy.check(host, name -> addresses);
        } catch (DestinationPolicy.RefusedDestinationException e) {
            throw new UnknownHostException(e.getMessage());
        }
        return addresses;
    }

    /** {@code require}: encrypted, the certificate of the server is not looked at, like the other databases. */
    private static SSLContext unverified() throws SQLException {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new AnyCertificate()}, null);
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
