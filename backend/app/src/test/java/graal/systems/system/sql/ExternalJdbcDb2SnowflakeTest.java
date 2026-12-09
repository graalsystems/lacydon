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
 * ADR 0094 (2026-10-27) : DB2 et Snowflake entrepôts externes de plein droit — les mêmes garde-fous que
 * les cinq autres (hôte contrôlé, URL sans paramètre, options par {@link Properties}), plus ce que
 * chacun impose. Snowflake n'a pas de conteneur : ces tests SONT sa preuve hors compte réel.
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

    // ── Snowflake : l'hôte ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Snowflake : l'hôte se déduit du compte (orgname-accountname, localisateur à région) ; port 443")
    void snowflakeHostFromAccount() {
        assertThat(ExternalJdbc.url(snowflake("acme-prod", null), PUBLIC))
                .isEqualTo("jdbc:snowflake://acme-prod.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake("xy12345.eu-west-1", null), PUBLIC))
                .isEqualTo("jdbc:snowflake://xy12345.eu-west-1.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake("ACME_PROD", null), PUBLIC)).as("souligné → tiret dans le nom d'hôte")
                .isEqualTo("jdbc:snowflake://acme-prod.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake(null, "xy12345.eu-west-1.privatelink.snowflakecomputing.com"), PUBLIC))
                .as("PrivateLink").isEqualTo("jdbc:snowflake://xy12345.eu-west-1.privatelink.snowflakecomputing.com:443/");
        assertThat(ExternalJdbc.url(snowflake(null, "acme.cn-north-1.snowflakecomputing.cn"), PUBLIC))
                .isEqualTo("jdbc:snowflake://acme.cn-north-1.snowflakecomputing.cn:443/");
    }

    @Test
    @DisplayName("REFUS Snowflake : un hôte hors des domaines de Snowflake, un compte injecté, ni compte ni hôte")
    void snowflakeHostOutsideTheServiceIsRefused() {
        for (String host : List.of(PUBLIC_IP, "evil.example", "snowflakecomputing.com", ".snowflakecomputing.com",
                "snowflakecomputing.com.evil.example", "acme.snowflakecomputing.com.evil.example", "acmesnowflakecomputing.com")) {
            assertInvalid(() -> ExternalJdbc.url(snowflake(null, host), PUBLIC), host);
        }
        for (String account : List.of("acme/../x", "acme?authenticator=externalbrowser", "acme:1", "acme@evil", "-acme",
                "acme.evil.example/x", "acme prod", "acme;x")) {
            assertInvalid(() -> ExternalJdbc.url(snowflake(account, null), PUBLIC), account);
        }
        assertInvalid(() -> ExternalJdbc.url(snowflake(null, null), PUBLIC), "ni compte ni hôte");
        // Un hôte de Snowflake qui résout vers une adresse interne reste refusé (anti-SSRF commun).
        assertInvalid(() -> ExternalJdbc.url(snowflake("acme-prod", null),
                name -> new InetAddress[]{InetAddress.getByName("10.0.0.5")}), "résolution interne");
    }

    @Test
    @DisplayName("Snowflake : toujours chiffré et vérifié — ssl_mode disable et require refusés, verify accepté")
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

    // ── Snowflake : les propriétés ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Snowflake : base, schéma, entrepôt de calcul et rôle par Properties ; OCSP vérifié, PUT/GET coupés, JSON")
    void snowflakeProperties() {
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setWarehouse("COMPUTE_WH");
        o.setRole("ANALYST");
        Properties p = ExternalJdbc.properties(o, "GRAAL_READER", "mot-de-passe-factice");
        assertThat(p.getProperty("user")).isEqualTo("GRAAL_READER");
        assertThat(p.getProperty("password")).isEqualTo("mot-de-passe-factice");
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
    @DisplayName("REFUS Snowflake : entrepôt de calcul ou rôle hors identifiant non quoté ; authentification inconnue")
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
    @DisplayName("Snowflake par paire de clés : la clé PKCS#8 du secret devient un PrivateKey ; aucun mot de passe posé")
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
        assertThat(p.getProperty("password")).as("ni mot de passe, ni clé en texte").isNull();
        assertThat(p.getProperty("authenticator")).as("le pilote déduit SNOWFLAKE_JWT de privateKey").isNull();

        // Collée dans un champ masqué : les retours à la ligne ont disparu.
        String oneLine = pem.replace("\n", "");
        assertThat(ExternalJdbc.properties(o, "GRAAL_SERVICE", oneLine).get("privateKey")).isInstanceOf(PrivateKey.class);
        o.setAuthentication("KEY_PAIR");
        assertThat(ExternalJdbc.properties(o, "GRAAL_SERVICE", pem).get("privateKey")).as("casse indifférente").isNotNull();
    }

    @Test
    @DisplayName("REFUS paire de clés : clé absente, chiffrée, PKCS#1 ou illisible — sans jamais citer la clé")
    void snowflakeBadKeysAreRefused() {
        SnowflakeOptions o = snowflake("acme-prod", null);
        o.setAuthentication("key_pair");
        String marker = "Q0xFLUZBQ1RJQ0UtMTIz";
        for (String bad : new String[]{null, "", "pas-une-cle-" + marker,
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
    @DisplayName("Snowflake : un échec de connexion masque la clé privée et rend DATAWAREHOUSE_UNAVAILABLE")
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
    @DisplayName("DB2 : URL sans paramètre ; base ou schéma porteurs de propriétés JCC (:prop=val;) refusés")
    void db2Url() {
        assertThat(ExternalJdbc.url(db2("BLUDB", "APP"))).isEqualTo("jdbc:db2://203.0.113.7:50000/BLUDB");
        assertInvalid(() -> ExternalJdbc.url(db2("BLUDB:traceFile=/tmp/x;", null)), "base :prop=val;");
        assertInvalid(() -> ExternalJdbc.url(db2("BLUDB", "APP;sslConnection=false")), "schéma ;");
        DB2Options internal = db2("BLUDB", null);
        internal.setHost("10.0.0.5");
        assertInvalid(() -> ExternalJdbc.url(internal), "adresse privée");
    }

    @Test
    @DisplayName("DB2 : schéma courant, TLS traduit (sslConnection, nom d'hôte vérifié en verify), réacheminement client coupé")
    void db2Properties() {
        Properties none = ExternalJdbc.properties(db2("BLUDB", "APP"), "db2inst1", "mot-de-passe-factice");
        assertThat(none.getProperty("currentSchema")).isEqualTo("APP");
        assertThat(none.getProperty("sslConnection")).as("défaut du pilote").isNull();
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
        assertInvalid(() -> sslOf("plaintext"), "mode inconnu");
        // CURRENT SCHEMA est sensible à la casse pour JCC : le schéma déclaré en minuscules est replié.
        assertThat(ExternalJdbc.properties(db2("BLUDB", "compta"), "u", "p").getProperty("currentSchema"))
                .isEqualTo("COMPTA");
    }

    private static Properties sslOf(String mode) {
        ExternalDataWarehouseOptions o = db2("BLUDB", null);
        o.setSslMode(mode);
        return ExternalJdbc.properties(o, "u", "p");
    }

    @Test
    @DisplayName("pilotes : JCC d'IBM et Snowflake 4.x, par leurs classes officielles")
    void drivers() {
        assertThat(ExternalJdbc.driver(new DB2Options())).isEqualTo("com.ibm.db2.jcc.DB2Driver");
        assertThat(ExternalJdbc.driver(new SnowflakeOptions())).isEqualTo("net.snowflake.client.api.driver.SnowflakeDriver");
        assertThat(ExternalJdbc.type(new DB2Options())).isEqualTo("db2");
        assertThat(ExternalJdbc.type(new SnowflakeOptions())).isEqualTo("snowflake");
    }
}
