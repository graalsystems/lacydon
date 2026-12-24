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
import graal.systems.system.DB2Options;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.SnowflakeOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0094 (2026-10-27): DB2 and Snowflake as full external warehouses — the same guardrails as
 * the other five (controlled host, URL without parameters, options through {@link Properties}), plus what
 * each one imposes. Snowflake has no container: these tests ARE its proof without a real account.
 */
class ExternalJdbcDb2SnowflakeTest {

    private static final String PUBLIC_IP = "203.0.113.7";
    private static final ExternalJdbc.Resolver PUBLIC = name -> new InetAddress[]{InetAddress.getByName(PUBLIC_IP)};

    private static SnowflakeOptions snowflake(String account, String host) {
        SnowflakeOptions o = new SnowflakeOptions();
        o.setAccount(account);
        o.setHost(host);
        o.setDatabase("ANALYTICS");
        o.setSchema("PUBLIC");
        return o;
    }

    private static DB2Options db2(String database, String schema) {
        DB2Options o = new DB2Options();
        o.setHost(PUBLIC_IP);
        o.setPort(50000);
        o.setDatabase(database);
        o.setSchema(schema);
        return o;
    }

    private static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    private static void assertInvalid(Runnable call, String why) {
        assertThatThrownBy(call::run).as(why).isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("DATAWAREHOUSE_INVALID"));
    }

    // ── Snowflake: the host ────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Snowflake: the host is deduced from the account (orgname-accountname, locator with region); port 443")
    void snowflakeHostFromAccount() {
        assertThat(ExternalJdbc.url(snowflake("acme-prod", null), PUBLIC))
                .isEqualTo("jdbc:snowflake://acme-prod.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake("xy12345.eu-west-1", null), PUBLIC))
                .isEqualTo("jdbc:snowflake://xy12345.eu-west-1.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake("ACME_PROD", null), PUBLIC)).as("underscore → hyphen in the host name")
                .isEqualTo("jdbc:snowflake://acme-prod.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake(null, "xy12345.eu-west-1.privatelink.snowflakecomputing.com"), PUBLIC))
                .as("PrivateLink").isEqualTo("jdbc:snowflake://xy12345.eu-west-1.privatelink.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake(null, "acme.cn-north-1.snowflakecomputing.cn"), PUBLIC))
                .isEqualTo("jdbc:snowflake://acme.cn-north-1.snowflakecomputing.cn:443/");
    }

    @Test
    @DisplayName("Snowflake REFUSAL: a host outside the Snowflake domains, an injected account, neither account nor host")
    void snowflakeHostOutsideTheServiceIsRefused() {
        for (String host : List.of(PUBLIC_IP, "evil.example", "snowflakecomputing.com", ".snowflakecomputing.com",
                "snowflakecomputing.com.evil.example", "acme.snowflakecomputing.com.evil.example", "acmesnowflakecomputing.com")) {
            assertInvalid(() -> ExternalJdbc.url(snowflake(null, host), PUBLIC), host);
        }
        for (String account : List.of("acme/../x", "acme?authenticator=externalbrowser", "acme:1", "acme@evil", "-acme",
                "acme.evil.example/x", "acme prod", "acme;x")) {
            assertInvalid(() -> ExternalJdbc.url(snowflake(account, null), PUBLIC), account);
        }
        assertInvalid(() -> ExternalJdbc.url(snowflake(null, null), PUBLIC), "neither account nor host");
        // A Snowflake host that resolves to an internal address stays refused (common anti-SSRF).
        assertInvalid(() -> ExternalJdbc.url(snowflake("acme-prod", null),
                name -> new InetAddress[]{InetAddress.getByName("10.0.0.5")}), "internal resolution");
    }

    @Test
    @DisplayName("Snowflake: always encrypted and verified — ssl_mode disable and require refused, verify accepted")
    void snowflakeSslMode() {
        for (String mode : List.of("disable", "require")) {
            SnowflakeOptions o = snowflake("acme-prod", null);
            o.setSslMode(mode);
            assertInvalid(() -> ExternalJdbc.url(o, PUBLIC), mode);
        }
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setSslMode("verify");
        assertThat(ExternalJdbc.url(o, PUBLIC)).startsWith("jdbc:snowflake://");
    }

    // ── Snowflake: the properties ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Snowflake: database, schema, compute warehouse and role through Properties; OCSP verified, PUT/GET disabled, JSON")
    void snowflakeProperties() {
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setWarehouse("COMPUTE_WH");
        o.setRole("ANALYST");
        Properties p = ExternalJdbc.properties(o, "GRAAL_READER", "password-dummy");
        assertThat(p.getProperty("user")).isEqualTo("GRAAL_READER");
        assertThat(p.getProperty("password")).isEqualTo("password-dummy");
        assertThat(p.getProperty("db")).isEqualTo("ANALYTICS");
        assertThat(p.getProperty("schema")).isEqualTo("PUBLIC");
        assertThat(p.getProperty("warehouse")).isEqualTo("COMPUTE_WH");
        assertThat(p.getProperty("role")).isEqualTo("ANALYST");
        assertThat(p.getProperty("disableOCSPChecks")).isEqualTo("false");
        assertThat(p.getProperty("enablePutGet")).isEqualTo("false");
        assertThat(p.getProperty("JDBC_QUERY_RESULT_FORMAT")).isEqualTo("JSON");
        for (String k : List.of("authenticator", "private_key_file", "private_key_base64", "private_key_pwd", "token",
                "proxyHost", "useProxy", "client_config_file", "tracing", "serverURL", "oauthTokenRequestUrl",
                "workloadIdentityProvider", "insecureMode", "privateKey")) {
            assertThat(p.get(k)).as(k).isNull();
        }
    }

    @Test
    @DisplayName("Snowflake REFUSAL: compute warehouse or role that is not an unquoted identifier; unknown authentication")
    void snowflakeIdentifiersAreChecked() {
        for (String bad : List.of("WH;DROP", "WH\"", "WH x", "1WH", "WH&role=ACCOUNTADMIN")) {
            SnowflakeOptions w = snowflake("acme-prod", null);
            w.setWarehouse(bad);
            assertInvalid(() -> ExternalJdbc.properties(w, "u", "p"), "warehouse " + bad);
            SnowflakeOptions r = snowflake("acme-prod", null);
            r.setRole(bad);
            assertInvalid(() -> ExternalJdbc.properties(r, "u", "p"), "role " + bad);
        }
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setAuthentication("externalbrowser");
        assertInvalid(() -> ExternalJdbc.properties(o, "u", "p"), "authenticator SSO");
        o.setAuthentication("oauth");
        assertInvalid(() -> ExternalJdbc.properties(o, "u", "p"), "oauth");
    }

    @Test
    @DisplayName("Snowflake by key pair: the PKCS#8 key of the secret becomes a PrivateKey; no password set")
    void snowflakeKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        PrivateKey key = generator.generateKeyPair().getPrivate();
        String body = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(key.getEncoded());
        String pem = ExternalJdbc.PEM_BEGIN + "\n" + body + "\n" + ExternalJdbc.PEM_END + "\n";

        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setAuthentication("key_pair");
        Properties p = ExternalJdbc.properties(o, "GRAAL_SERVICE", pem);
        assertThat(p.get("privateKey")).isInstanceOf(PrivateKey.class);
        assertThat(((PrivateKey) p.get("privateKey")).getEncoded()).isEqualTo(key.getEncoded());
        assertThat(p.getProperty("password")).as("neither a password nor a key as text").isNull();
        assertThat(p.getProperty("authenticator")).as("the driver deduces SNOWFLAKE_JWT from privateKey").isNull();

        // Pasted into a masked field: the line breaks disappeared.
        String oneLine = pem.replace("\n", "");
        assertThat(ExternalJdbc.properties(o, "GRAAL_SERVICE", oneLine).get("privateKey")).isInstanceOf(PrivateKey.class);
        o.setAuthentication("KEY_PAIR");
        assertThat(ExternalJdbc.properties(o, "GRAAL_SERVICE", pem).get("privateKey")).as("case insensitive").isNotNull();
    }

    @Test
    @DisplayName("key pair REFUSAL: key absent, encrypted, PKCS#1 or unreadable — without ever quoting the key")
    void snowflakeBadKeysAreRefused() {
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setAuthentication("key_pair");
        String marker = "Q0xFLUZBQ1RJQ0UtMTIz";
        for (String bad : new String[]{null, "", "not-a-key-" + marker,
                ExternalJdbc.PEM_BEGIN + marker + "!!" + ExternalJdbc.PEM_END,
                ExternalJdbc.PEM_BEGIN + marker + ExternalJdbc.PEM_END,
                "-----BEGIN ENCRYPTED" + " PRIVATE KEY-----\n" + marker + "\n-----END ENCRYPTED PRIVATE KEY-----",
                "-----BEGIN RSA" + " PRIVATE KEY-----\n" + marker + "\n-----END RSA PRIVATE KEY-----"}) {
            assertThatThrownBy(() -> ExternalJdbc.properties(o, "u", bad))
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> {
                        assertThat(code(e)).isEqualTo("DATAWAREHOUSE_INVALID");
                        assertThat(e.getMessage()).doesNotContain(marker);
                    });
        }
    }

    @Test
    @DisplayName("Snowflake: a connection failure masks the private key and returns DATAWAREHOUSE_UNAVAILABLE")
    void snowflakeConnectionFailure() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String pem = ExternalJdbc.PEM_BEGIN + Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + ExternalJdbc.PEM_END;
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setAuthentication("key_pair");
        List<String> urls = new java.util.ArrayList<>();
        ExternalJdbc.Connector failing = (url, props) -> {
            urls.add(url);
            throw new java.sql.SQLException("JWT token is invalid for " + pem, "08001");
        };
        assertThatThrownBy(() -> ExternalJdbc.connect("dw-sf", o, "GRAAL_SERVICE", pem, PUBLIC, failing))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    assertThat(code(e)).isEqualTo("DATAWAREHOUSE_UNAVAILABLE");
                    assertThat(e.getMessage()).doesNotContain("JWT", pem.substring(40, 80));
                });
        assertThat(urls).containsExactly("jdbc:snowflake://acme-prod.snowflakecomputing.com:443/");
    }

    // ── DB2 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DB2: URL without parameter; database or schema carrying JCC properties (:prop=val;) refused")
    void db2Url() {
        assertThat(ExternalJdbc.url(db2("BLUDB", "APP"))).isEqualTo("jdbc:db2://203.0.113.7:50000/BLUDB");
        assertInvalid(() -> ExternalJdbc.url(db2("BLUDB:traceFile=/tmp/x;", null)), "base :prop=val;");
        assertInvalid(() -> ExternalJdbc.url(db2("BLUDB", "APP;sslConnection=false")), "schema ;");
        DB2Options internal = db2("BLUDB", null);
        internal.setHost("10.0.0.5");
        assertInvalid(() -> ExternalJdbc.url(internal), "private address");
    }

    @Test
    @DisplayName("DB2: current schema, translated TLS (sslConnection, host name verified in verify), client reroute disabled")
    void db2Properties() {
        Properties none = ExternalJdbc.properties(db2("BLUDB", "APP"), "db2inst1", "password-dummy");
        assertThat(none.getProperty("currentSchema")).isEqualTo("APP");
        assertThat(none.getProperty("sslConnection")).as("driver default").isNull();
        assertThat(none.getProperty("maxRetriesForClientReroute")).isEqualTo("0");
        assertThat(none.getProperty("enableClientAffinitiesList")).isEqualTo("2");
        assertThat(none.getProperty("enableSeamlessFailover")).isEqualTo("2");
        assertThat(none.getProperty("enableSysplexWLB")).isEqualTo("false");
        assertThat(none.getProperty("loginTimeout")).isEqualTo("30");
        for (String k : List.of("traceFile", "traceDirectory", "pluginName", "pluginClassName", "securityMechanism",
                "sslTrustStoreLocation", "sslKeyStoreLocation", "clientRerouteAlternateServerName", "gssCredential")) {
            assertThat(none.get(k)).as(k).isNull();
        }
        assertThat(sslOf("disable").getProperty("sslConnection")).isEqualTo("false");
        assertThat(sslOf("require").getProperty("sslConnection")).isEqualTo("true");
        assertThat(sslOf("require").getProperty("sslClientHostnameValidation")).isNull();
        assertThat(sslOf("verify").getProperty("sslConnection")).isEqualTo("true");
        assertThat(sslOf("verify").getProperty("sslClientHostnameValidation")).isEqualTo("BASIC");
        assertInvalid(() -> sslOf("plaintext"), "mode unknown");
        // CURRENT SCHEMA is case-sensitive for JCC: the schema declared in lowercase is folded.
        assertThat(ExternalJdbc.properties(db2("BLUDB", "accounting"), "u", "p").getProperty("currentSchema"))
                .isEqualTo("ACCOUNTING");
    }

    private static Properties sslOf(String mode) {
        ExternalDataWarehouseOptions o = db2("BLUDB", null);
        o.setSslMode(mode);
        return ExternalJdbc.properties(o, "u", "p");
    }

    @Test
    @DisplayName("drivers: IBM JCC and Snowflake 4.x, by their official classes")
    void drivers() {
        assertThat(ExternalJdbc.driver(new DB2Options())).isEqualTo("com.ibm.db2.jcc.DB2Driver");
        assertThat(ExternalJdbc.driver(new SnowflakeOptions())).isEqualTo("net.snowflake.client.api.driver.SnowflakeDriver");
        assertThat(ExternalJdbc.type(new DB2Options())).isEqualTo("db2");
        assertThat(ExternalJdbc.type(new SnowflakeOptions())).isEqualTo("snowflake");
    }
}
