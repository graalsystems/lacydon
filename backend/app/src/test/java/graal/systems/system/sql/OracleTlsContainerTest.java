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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.OracleOptions;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import oracle.security.pki.OracleWallet;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ssl_mode} of Oracle (ADR 0141) against a REAL Oracle Free 23 with a TCPS listener: certificates made here,
 * the server's auto-login wallet built with Oracle's PKI library and copied into the container, the connections
 * opened through the production path ({@link ExternalJdbc}, the SQL page adapter, the connection probe, the URL
 * handed to jobs). Which protocol was used is asked to the DATABASE ({@code NETWORK_PROTOCOL}).
 *
 * <p>Docker required; skipped where the published ports cannot be reached through a non-loopback address.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class OracleTlsContainerTest {

    private static final int TCPS = 2484;
    private static final int TCP = 1521;
    /** In the certificate of the listener's second wallet, which does not carry the address the tests dial. */
    private static final String OTHER_NAME = "other.graal.test";
    private static final String STORE_PASSWORD = "changeit";
    private static final Tenant TENANT = tenant();
    private static final String HOST = hostAddress();

    @TempDir
    static Path dir;

    private static OracleContainer db;
    /** The listener's usual certificate (the address the tests dial) and one that does not carry that address. */
    private static Path rightName;
    private static Path wrongName;
    /** A trust store that holds the authority which signed the server's certificate, and one that holds another. */
    private static Path trusted;
    private static Path stranger;

    @BeforeAll
    static void start() throws Exception {
        KeyPair caKey = key();
        X509Certificate ca = certificate("CN=graal test ca", caKey, "CN=graal test ca", caKey, null);
        KeyPair otherKey = key();
        X509Certificate other = certificate("CN=another ca", otherKey, "CN=another ca", otherKey, null);
        KeyPair serverKey = key();
        rightName = wallet("right", serverKey, certificate("CN=db.graal.test", serverKey, "CN=graal test ca", caKey,
                new GeneralNames(new GeneralName(GeneralName.iPAddress, HOST))), ca);
        wrongName = wallet("wrong", serverKey, certificate("CN=" + OTHER_NAME, serverKey, "CN=graal test ca", caKey,
                new GeneralNames(new GeneralName(GeneralName.dNSName, OTHER_NAME))), ca);
        trusted = trustStore("trusted.p12", ca);
        stranger = trustStore("stranger.p12", other);

        db = new OracleContainer(DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart"))
                .withStartupTimeout(Duration.ofMinutes(10));
        db.addExposedPort(TCPS);
        db.withCopyToContainer(MountableFile.forHostPath(rightName, 0644), "/tmp/cwallet.sso");
        db.start();
        listenWithTls();
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, db.getMappedPort(TCPS)), 3_000);
        } catch (java.io.IOException e) {
            Assumptions.abort("the container is unreachable through " + HOST + ": " + e.getMessage());
        }
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.stop();
        }
    }

    @Test
    @DisplayName("verify, the CA trusted: connected, and the database says tcps")
    void verifyWithTheRightAuthority() throws Exception {
        assertThat(trusting(trusted, () -> protocol(HOST, TCPS, "verify"))).isEqualTo("tcps");
    }

    @Test
    @DisplayName("verify, another CA: refused")
    void verifyWithAnotherAuthority() {
        assertUnavailable(() -> trusting(stranger, () -> protocol(HOST, TCPS, "verify")));
    }

    @Test
    @DisplayName("verify, the CA trusted but a certificate without the name dialed: refused (require takes it)")
    void verifyWithAnotherName() throws Exception {
        servedWith(wrongName);
        try {
            assertUnavailable(() -> trusting(trusted, () -> protocol(HOST, TCPS, "verify")));
            assertThat(trusting(trusted, () -> protocol(HOST, TCPS, "require"))).isEqualTo("tcps");
            String url = OracleOptions.jobJdbcUrl(HOST, db.getMappedPort(TCPS), db.getDatabaseName(), "verify");
            assertThatThrownBy(() -> trusting(trusted,
                    () -> protocolOf(DriverManager.getConnection(url, db.getUsername(), db.getPassword()))))
                    .isInstanceOf(SQLException.class);
        } finally {
            servedWith(rightName);
        }
    }

    @Test
    @DisplayName("require, a CA nobody trusts: connected over tcps")
    void requireTakesAnyCertificate() throws Exception {
        assertThat(trusting(stranger, () -> protocol(HOST, TCPS, "require"))).isEqualTo("tcps");
        // And it does not leave the JVM trusting it: the next verify is refused.
        assertUnavailable(() -> trusting(stranger, () -> protocol(HOST, TCPS, "verify")));
    }

    @Test
    @DisplayName("require and verify on the clear port: refused, never a fall back to clear")
    void neverFallsBackToClear() {
        assertUnavailable(() -> trusting(trusted, () -> protocol(HOST, TCP, "require")));
        assertUnavailable(() -> trusting(trusted, () -> protocol(HOST, TCP, "verify")));
    }

    @Test
    @DisplayName("absent and disable stay in clear; neither gets through the TLS port")
    void clearAsBefore() throws Exception {
        assertThat(protocol(HOST, TCP, null)).isEqualTo("tcp");
        assertThat(protocol(HOST, TCP, "disable")).isEqualTo("tcp");
        assertUnavailable(() -> protocol(HOST, TCPS, "disable"));
    }

    @Test
    @DisplayName("SQL page and data connection (test, tables, preview): verify and require, through their own paths")
    void warehouseAndConnection() throws Exception {
        for (String mode : new String[]{"verify", "require"}) {
            Path store = "verify".equals(mode) ? trusted : stranger;
            OracleOptions o = options(HOST, TCPS, mode);
            JdbcDataWarehouseSqlAdapter adapter = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 30);
            adapter.setAllowedCidrs(HOST + "/32");
            DataWarehouse warehouse = warehouse(o);
            DataWarehouseQueryResult result = trusting(store, () -> adapter.query(TENANT, warehouse, secret(db.getPassword()),
                    ReadOnlySqlClassifier.classify("SELECT SYS_CONTEXT('USERENV','NETWORK_PROTOCOL') FROM dual"), 0, 10).block());
            assertThat(String.valueOf(result.getRows().get(0).get(0))).as(mode).isEqualTo("tcps");

            DataConnection c = connection(HOST, TCPS, mode);
            JdbcConnectionProbe probe = new JdbcConnectionProbe();
            probe.setAllowedCidrs(HOST + "/32");
            assertThat(trusting(store, () -> probe.test(c, db.getPassword())).isOk()).as(mode).isTrue();
            assertThat(trusting(store, () -> probe.inspect(c, db.getPassword(), null, 5)).getObjects()).as(mode).isNotNull();
        }
        JdbcConnectionProbe probe = new JdbcConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        assertThat(trusting(stranger, () -> probe.test(connection(HOST, TCPS, "verify"), db.getPassword())).isOk()).isFalse();
    }

    @Test
    @DisplayName("the URL handed to a job: tcps; the job checks the certificate in verify AND in require")
    void jobUrl() throws Exception {
        int port = db.getMappedPort(TCPS);
        for (String mode : new String[]{"verify", "require"}) {
            String url = OracleOptions.jobJdbcUrl(HOST, port, db.getDatabaseName(), mode);
            assertThat(trusting(trusted, () -> protocolOf(DriverManager.getConnection(url, db.getUsername(), db.getPassword()))))
                    .as(mode).isEqualTo("tcps");
            assertThatThrownBy(() -> trusting(stranger,
                    () -> protocolOf(DriverManager.getConnection(url, db.getUsername(), db.getPassword()))))
                    .as(mode).isInstanceOf(SQLException.class).hasMessageContaining("PKIX");
        }
        // A job under verify never goes through the clear port either.
        String clear = OracleOptions.jobJdbcUrl(HOST, db.getMappedPort(TCP), db.getDatabaseName(), "verify");
        assertThatThrownBy(() -> trusting(trusted,
                () -> protocolOf(DriverManager.getConnection(clear, db.getUsername(), db.getPassword()))))
                .isInstanceOf(SQLException.class);
    }

    // ── The server ─────────────────────────────────────────────────────────────────────────────

    /** A second listening address, TCPS, on the running database; the clear one stays. */
    private static void listenWithTls() throws Exception {
        String script = """
                set -e
                D=$ORACLE_HOME/network/admin
                mkdir -p /tmp/wallet && cp -f /tmp/cwallet.sso /tmp/wallet/
                WALLET='WALLET_LOCATION = (SOURCE = (METHOD = FILE)(METHOD_DATA = (DIRECTORY = /tmp/wallet)))'
                printf '%s\\n' 'LISTENER =' ' (DESCRIPTION_LIST =' '  (DESCRIPTION =' \\
                  '   (ADDRESS = (PROTOCOL = IPC)(KEY = EXTPROC_FOR_FREE))' \\
                  '   (ADDRESS = (PROTOCOL = TCP)(HOST = 0.0.0.0)(PORT = 1521))' \\
                  '   (ADDRESS = (PROTOCOL = TCPS)(HOST = 0.0.0.0)(PORT = 2484))))' \\
                  'DEFAULT_SERVICE_LISTENER = FREE' "$WALLET" 'SSL_CLIENT_AUTHENTICATION = FALSE' > $D/listener.ora
                printf '%s\\n' "$WALLET" 'SSL_CLIENT_AUTHENTICATION = FALSE' > /tmp/tls.ora
                grep -q '^WALLET_LOCATION' $D/sqlnet.ora 2>/dev/null || cat /tmp/tls.ora >> $D/sqlnet.ora
                lsnrctl stop > /dev/null
                lsnrctl start
                for i in $(seq 60); do
                  printf 'alter system register;\\nexit\\n' | sqlplus -s / as sysdba > /dev/null
                  lsnrctl services | grep -qi freepdb1 && exit 0
                  sleep 2
                done
                exit 1
                """;
        var result = db.execInContainer("bash", "-c", script);
        assertThat(result.getExitCode()).as(result.getStdout() + result.getStderr()).isZero();
    }

    /** The listener restarted on another wallet: the certificate the next connections are shown. */
    private static void servedWith(Path wallet) throws Exception {
        db.copyFileToContainer(MountableFile.forHostPath(wallet, 0644), "/tmp/cwallet.sso");
        listenWithTls();
    }

    /** The server's auto-login wallet: its key and certificate, and the authority. */
    private static Path wallet(String name, KeyPair key, X509Certificate certificate, X509Certificate authority) throws Exception {
        // The JDK's own PKCS12, by name: the first wallet leaves Oracle's provider registered in the JVM.
        KeyStore store = KeyStore.getInstance("PKCS12", "SunJSSE");
        store.load(null, null);
        store.setKeyEntry("server", key.getPrivate(), STORE_PASSWORD.toCharArray(), new Certificate[]{certificate, authority});
        Path p12 = dir.resolve(name + ".p12");
        try (OutputStream out = Files.newOutputStream(p12)) {
            store.store(out, STORE_PASSWORD.toCharArray());
        }
        Path wallet = Files.createDirectory(dir.resolve(name));
        OracleWallet oracle = new OracleWallet();
        oracle.createSSO();
        oracle.importPKCS12File(p12.toString(), STORE_PASSWORD.toCharArray());
        oracle.saveAs(wallet.toString());
        assertThat(Files.size(wallet.resolve("cwallet.sso"))).as(name + " wallet").isGreaterThan(1000);
        return wallet.resolve("cwallet.sso");
    }

    private static KeyPair key() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /** {@code names == null}: an authority, otherwise a server certificate with these subject alternative names. */
    private static X509Certificate certificate(String subject, KeyPair key, String issuer, KeyPair issuerKey,
                                               GeneralNames names) throws Exception {
        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(new X500Name(issuer),
                BigInteger.valueOf(System.nanoTime()), new Date(now - 3_600_000), new Date(now + 86_400_000),
                new X500Name(subject), key.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(names == null));
        if (names != null) {
            builder.addExtension(Extension.subjectAlternativeName, false, names);
        }
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(issuerKey.getPrivate())));
    }

    private static Path trustStore(String file, X509Certificate authority) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", authority);
        Path path = dir.resolve(file);
        try (OutputStream out = Files.newOutputStream(path)) {
            store.store(out, STORE_PASSWORD.toCharArray());
        }
        return path;
    }

    // ── The client ─────────────────────────────────────────────────────────────────────────────

    /** Runs with this file as the JVM's trust store, which is how an operator adds a private authority. */
    private static <T> T trusting(Path store, Callable<T> call) throws Exception {
        String previous = System.getProperty("javax.net.ssl.trustStore");
        String previousPassword = System.getProperty("javax.net.ssl.trustStorePassword");
        System.setProperty("javax.net.ssl.trustStore", store.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", STORE_PASSWORD);
        try {
            return call.call();
        } finally {
            restore("javax.net.ssl.trustStore", previous);
            restore("javax.net.ssl.trustStorePassword", previousPassword);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    private static String protocol(String host, int internalPort, String mode) throws SQLException {
        ExternalJdbc.Resolver resolver = name -> new InetAddress[]{InetAddress.getByName(HOST)};
        return protocolOf(ExternalJdbc.connect("dw-1", options(host, internalPort, mode), db.getUsername(), db.getPassword(),
                resolver, ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(HOST + "/32")));
    }

    private static String protocolOf(Connection connection) throws SQLException {
        try (Connection c = connection;
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select sys_context('USERENV','NETWORK_PROTOCOL') from dual")) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1).toLowerCase(Locale.ROOT);
        }
    }

    private static void assertUnavailable(Callable<?> call) {
        assertThatThrownBy(call::call)
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_UNAVAILABLE"));
    }

    private static OracleOptions options(String host, int internalPort, String mode) {
        OracleOptions o = new OracleOptions();
        o.setHost(host);
        o.setPort(db.getMappedPort(internalPort));
        o.setDatabase(db.getDatabaseName());
        o.setSslMode(mode);
        return o;
    }

    private static DataConnection connection(String host, int internalPort, String mode) {
        DataConnection c = new DataConnection();
        c.setId("c-oracle");
        c.setType(DataConnection.ORACLE);
        c.setHost(host);
        c.setPort(db.getMappedPort(internalPort));
        c.setDatabase(db.getDatabaseName());
        c.setSchema(db.getUsername().toUpperCase(Locale.ROOT));
        c.setUsername(db.getUsername());
        c.setSslMode(mode);
        return c;
    }

    private static DataWarehouse warehouse(OracleOptions options) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setType("external");
        dw.setUsername(db.getUsername());
        dw.setOptions(options);
        return dw;
    }

    private static Secret secret(String value) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        return tenant;
    }

    private static String hostAddress() {
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress a : java.util.Collections.list(nic.getInetAddresses())) {
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (java.net.SocketException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("no private IPv4 address on this workstation");
    }
}
