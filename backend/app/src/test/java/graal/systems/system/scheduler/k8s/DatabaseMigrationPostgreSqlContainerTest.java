package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataWarehouse;
import graal.systems.system.PostgreSQLOptions;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The URL a {@code database-migration} run is given ({@link JdbcUtils}), against a real PostgreSQL: first without
 * TLS, then with it. What the connection is, the SERVER says ({@code pg_stat_ssl}). The JVM's trust store is the
 * default {@link SSLContext}, and the home directory is empty: no {@code ~/.postgresql/root.crt}, like a run's pod.
 */
@Testcontainers(disabledWithoutDocker = true)
class DatabaseMigrationPostgreSqlContainerTest {

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

    @TempDir
    static Path home;

    @Test
    @DisplayName("a server without TLS, then with it: every mode does what it says, or refuses")
    void everyModeAgainstARealServer() throws Exception {
        KeyPair key = key();
        X509Certificate named = certificate(key, DB.getHost());
        X509Certificate misnamed = certificate(key, "other.graal.test");

        // In clear only: require and verify are refused, not silently in clear; absent and disable as before.
        assertThat(tls(named, null, "external", null)).isFalse();
        assertThat(tls(named, "disable", "external", null)).isFalse();
        for (String mode : new String[]{"require", "verify"}) {
            assertThatThrownBy(() -> tls(named, mode, "external", null)).as(mode).isInstanceOf(SQLException.class);
        }
        assertThatThrownBy(() -> tls(named, null, "managed", named)).isInstanceOf(SQLException.class);

        serve(key, named);
        assertThat(tls(named, "require", "external", null)).isTrue();
        assertThat(tls(named, "verify", "external", null)).isTrue();
        assertThat(tls(named, "disable", "external", null)).isFalse();
        // A pinned certificate needs no trust store, and no other certificate does.
        assertThat(tls(misnamed, null, "managed", named)).isTrue();
        assertThatThrownBy(() -> tls(named, null, "managed", certificate(key(), DB.getHost())))
                .isInstanceOf(SQLException.class);
        assertThat(tls(misnamed, "require", "external", null)).isTrue();
        assertThatThrownBy(() -> tls(misnamed, "verify", "external", null)).isInstanceOf(SQLException.class);

        // The right authority, a certificate that does not carry the name dialed.
        serve(key, misnamed);
        assertThat(tls(misnamed, "require", "external", null)).isTrue();
        assertThatThrownBy(() -> tls(misnamed, "verify", "external", null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> tls(misnamed, null, "managed", misnamed)).isInstanceOf(SQLException.class);
    }

    /** Whether the server sees TLS on the connection opened with the migration URL, the JVM trusting {@code trusted}. */
    private static boolean tls(X509Certificate trusted, String mode, String type, X509Certificate pinned) throws Exception {
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setHost(DB.getHost());
        options.setPort(DB.getMappedPort(5432));
        options.setDatabase(DB.getDatabaseName());
        options.setSchema("public");
        options.setSslMode(mode);
        options.setTlsCertificate(pinned == null ? null : pem("CERTIFICATE", pinned.getEncoded()));
        DataWarehouse dw = new DataWarehouse();
        dw.setType(type);
        dw.setOptions(options);
        String url = JdbcUtils.getUrl(dw, TemplateModels.tenant(), null);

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
        try (Connection c = DriverManager.getConnection(url, DB.getUsername(), DB.getPassword());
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

    /** A self-signed server certificate for one name or address. */
    private static X509Certificate certificate(KeyPair key, String name) throws Exception {
        long now = System.currentTimeMillis();
        X500Name subject = new X500Name("CN=" + name);
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject,
                BigInteger.valueOf(System.nanoTime()), new Date(now - 3_600_000), new Date(now + 86_400_000),
                subject, key.getPublic());
        int type = name.matches("[0-9.]+") ? GeneralName.iPAddress : GeneralName.dNSName;
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName(type, name)));
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate())));
    }
}
