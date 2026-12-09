package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Garde;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hygiene des dependances (dettes 7, 11 et 24 de {@code backend/CLAUDE.md}, 2026-10-03) : ce qui a
 * ete retire du classpath ne revient pas par un import.
 * <ul>
 *   <li>HttpComponents 4.x ({@code org.apache.http}) : en fin de vie, plus epingle. Il reste
 *       TRANSITIF de keycloak-admin-client (moteur de resteasy-client) ; notre code passe par
 *       HttpClient 5 ({@code org.apache.hc}), gere par Boot ;</li>
 *   <li>springdoc-openapi 1.5.8 (ligne Boot 2) : retire, {@code /docs/v100.yaml} sert le
 *       contrat sans lui ;</li>
 *   <li>stripe-java : retire, Stripe est hors perimetre v1.</li>
 *   <li>snowflake-jdbc : retire le 2026-10-03 (dette 11), REVENU le 2026-10-27 (ADR 0094, decision de
 *       Vincent : Snowflake entrepot de plein droit) en scope {@code runtime} — aucune classe de graal-api
 *       ne l'importe, tout passe par {@code java.sql} ;</li>
 *   <li>le pilote DB2 d'IBM ({@code com.ibm.db2:jcc}, licence IPLA sans droit de redistribution
 *       verifiable) ne doit JAMAIS entrer dans l'image : scope {@code test}, l'exploitant le fournit.</li>
 * </ul>
 */
@Garde
class DependencyHygieneTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("graal.systems");
    }

    @Test
    @DisplayName("aucune classe de graal-api n'importe HttpComponents 4, springdoc, Snowflake, IBM JCC ni Stripe")
    void noRetiredLibraryIsUsed() {
        assertThat(classes.size()).as("classes importees").isGreaterThan(1000);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                        "org.apache.http..", "org.springdoc..", "net.snowflake..", "com.ibm.db2..", "com.stripe..")
                .because("dettes 7, 11 et 24 ; ADR 0094 : les pilotes JDBC ne se parlent que par java.sql")
                .check(classes);
    }

    @Test
    @DisplayName("springdoc et Stripe ne sont plus sur le classpath ; HttpClient 5 et Snowflake (ADR 0094) le sont")
    void retiredLibrariesAreAbsent() {
        for (String gone : new String[]{
                "org.springdoc.core.SpringDocConfiguration",
                "com.stripe.Stripe"}) {
            assertThat(present(gone)).as(gone).isFalse();
        }
        assertThat(present("org.apache.hc.client5.http.impl.classic.HttpClients")).isTrue();
        assertThat(present("net.snowflake.client.api.driver.SnowflakeDriver")).isTrue();
    }

    @Test
    @DisplayName("ADR 0094 : le pilote DB2 d'IBM (com.ibm.db2:jcc) n'est jamais dans l'image (au plus en scope test)")
    void ibmDriverIsNeverShipped() throws Exception {
        java.nio.file.Path pom = java.nio.file.Path.of(System.getProperty("basedir", ".")).resolve("pom.xml");
        org.w3c.dom.Document doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom.toFile());
        org.w3c.dom.NodeList deps = doc.getElementsByTagName("dependency");
        int found = 0;
        for (int i = 0; i < deps.getLength(); i++) {
            org.w3c.dom.Element dep = (org.w3c.dom.Element) deps.item(i);
            if ("com.ibm.db2".equals(child(dep, "groupId"))) {
                found++;
                assertThat(child(dep, "scope")).as("scope de com.ibm.db2:" + child(dep, "artifactId")).isEqualTo("test");
            }
        }
        // Le dépôt public n'en porte aucune (licence IBM IPLA, non redistribuable) ; un exploitant qui rejoue
        // ExternalDriversTest l'ajoute, en scope test et une seule fois.
        assertThat(found).as("dependances com.ibm.db2 dans " + pom).isLessThanOrEqualTo(1);
    }

    private static String child(org.w3c.dom.Element parent, String tag) {
        org.w3c.dom.NodeList nodes = parent.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().strip();
    }

    @Test
    @DisplayName("une seule copie d'OkHttp sur le classpath (4.12, celle de MinIO) : plus d'okhttp-jvm 5 tiré par l'exporteur OTLP")
    void oneOkHttpOnTheClasspath() throws Exception {
        java.util.List<java.net.URL> copies = java.util.Collections.list(
                DependencyHygieneTest.class.getClassLoader().getResources("okhttp3/OkHttpClient.class"));
        assertThat(copies).as("copies de okhttp3.OkHttpClient : %s", copies).hasSize(1);
        assertThat(present("io.opentelemetry.exporter.sender.jdk.internal.JdkHttpSender")).as("exporteur OTLP sur le client du JDK").isTrue();
    }

    private static boolean present(String className) {
        try {
            Class.forName(className, false, DependencyHygieneTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
