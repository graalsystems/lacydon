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
import graal.systems.system.PostgreSQLOptions;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ssl_mode=verify} of an EXTERNAL PostgreSQL, and a MANAGED one pinned on its certificate, opened through
 * {@link ExternalJdbc#connect} against a real server. The JVM's trust store is the default {@link SSLContext}, and
 * the home directory is empty: no {@code ~/.postgresql/root.crt}, like graal-api's container.
 *
 * <p>Docker required; skipped where the published ports cannot be reached through a non-loopback address.</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class ExternalPostgreSqlTlsContainerTest {

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

    private static final String HOST = hostAddress();

    @TempDir
    static Path home;

    @Test
    @DisplayName("external verify: the JVM's trust store and the name; a pinned certificate alone for a managed one")
    void verifyAndPinned() throws Exception {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, DB.getMappedPort(5432)), 3_000);
        } catch (java.io.IOException e) {
            Assumptions.abort("the container is unreachable through " + HOST + ": " + e.getMessage());
        }
        KeyPair key = key();
        X509Certificate named = certificate(key, GeneralName.iPAddress, HOST);
        X509Certificate misnamed = certificate(key, GeneralName.dNSName, "other.graal.test");
        X509Certificate stranger = certificate(key(), GeneralName.iPAddress, HOST);

        serve(key, named);
        assertThat(tls(named, "verify", null)).isTrue();
        assertRefused(() -> tls(stranger, "verify", null));
        // Pinned: the certificate alone, whatever ssl_mode says and whatever the JVM trusts.
        assertThat(tls(stranger, "verify", named)).isTrue();
        assertRefused(() -> tls(named, "verify", stranger));

        serve(key, misnamed);
        assertRefused(() -> tls(misnamed, "verify", null));
        assertThat(tls(misnamed, "require", null)).isTrue();
    }

    private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_UNAVAILABLE"));
    }

    /** Whether the server sees TLS, the JVM trusting {@code trusted} and the warehouse pinning {@code pinned}. */
    private static boolean tls(X509Certificate trusted, String mode, X509Certificate pinned) throws Exception {
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setHost(HOST);
        options.setPort(DB.getMappedPort(5432));
        options.setDatabase(DB.getDatabaseName());
        options.setSslMode(mode);

        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("trusted", trusted);
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);

        SSLContext previous = SSLContext.getDefault();
        String previousHome = System.getProperty("user.home");
        SSLContext.setDefault(context);
        System.setProperty("user.home", home.toString());
        ExternalJdbc.Resolver resolver = name -> new InetAddress[]{InetAddress.getByName(name)};
        try (Connection c = ExternalJdbc.connect("dw-1", options, DB.getUsername(), DB.getPassword(), resolver,
                ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(HOST + "/32"), pinned == null ? null : pem("CERTIFICATE", pinned.getEncoded()));
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select ssl from pg_stat_ssl where pid = pg_backend_pid()")) {
            assertThat(rs.next()).isTrue();
            return rs.getBoolean(1);
        } finally {
            SSLContext.setDefault(previous);
            System.setProperty("user.home", previousHome);
        }
    }

    /** Turns TLS on, on the running server, with this certificate. */
    private static void serve(KeyPair key, X509Certificate certificate) throws Exception {
        DB.copyFileToContainer(Transferable.of(pem("CERTIFICATE", certificate.getEncoded())
                .getBytes(StandardCharsets.US_ASCII)), "/tmp/server.crt");
        DB.copyFileToContainer(Transferable.of(pem("PRIVATE" + " KEY", key.getPrivate().getEncoded())
                .getBytes(StandardCharsets.US_ASCII)), "/tmp/server.key");
        var result = DB.execInContainer("sh", "-c", "set -e; cp /tmp/server.crt /tmp/server.key /var/lib/postgresql/;"
                + " chown postgres /var/lib/postgresql/server.*; chmod 600 /var/lib/postgresql/server.key;"
                + " for q in \"ssl_cert_file='/var/lib/postgresql/server.crt'\""
                + " \"ssl_key_file='/var/lib/postgresql/server.key'\" \"ssl=on\"; do"
                + " psql -v ON_ERROR_STOP=1 -U " + DB.getUsername() + " -d " + DB.getDatabaseName()
                + " -c \"alter system set $q\"; done; psql -U " + DB.getUsername() + " -d " + DB.getDatabaseName()
                + " -c 'select pg_reload_conf()'");
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        Thread.sleep(1_000); // the reload is a signal: the next connections see it
    }

    private static String pem(String label, byte[] der) {
        return "-----BEGIN " + label + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
                + "\n-----END " + label + "-----\n";
    }

    private static KeyPair key() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /** A self-signed server certificate with one subject alternative name. */
    private static X509Certificate certificate(KeyPair key, int type, String name) throws Exception {
        long now = System.currentTimeMillis();
        X500Name subject = new X500Name("CN=graal test " + System.nanoTime());
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject,
                BigInteger.valueOf(System.nanoTime()), new Date(now - 3_600_000), new Date(now + 86_400_000),
                subject, key.getPublic());
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName(type, name)));
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate())));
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
