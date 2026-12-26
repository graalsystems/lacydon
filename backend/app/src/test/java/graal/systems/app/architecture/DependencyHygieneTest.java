package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dependency hygiene (debts 7, 11 and 24 of {@code backend/CLAUDE.md}, 2026-10-03): what has
 * been removed from the classpath does not come back through an import.
 * <ul>
 *   <li>HttpComponents 4.x ({@code org.apache.http}): end of life, no longer pinned. It remains
 *       a TRANSITIVE dependency of keycloak-admin-client (resteasy-client engine); our code goes through
 *       HttpClient 5 ({@code org.apache.hc}), managed by Boot;</li>
 *   <li>springdoc-openapi 1.5.8 (Boot 2 line): removed, {@code /docs/v100.yaml} serves the
 *       contract without it;</li>
 *   <li>stripe-java: removed, Stripe is out of v1 scope.</li>
 *   <li>snowflake-jdbc: removed on 2026-10-03 (debt 11), BACK on 2026-10-27 (ADR 0094, decision by
 *       Vincent: Snowflake as a full-fledged warehouse) in {@code runtime} scope — no graal-api class
 *       imports it, everything goes through {@code java.sql};</li>
 *   <li>IBM's DB2 driver ({@code com.ibm.db2:jcc}, IPLA license without verifiable redistribution
 *       right) must NEVER enter the image: {@code test} scope, the operator supplies it.</li>
 * </ul>
 */
@Guard
class DependencyHygieneTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("graal.systems");
    }

    /** Every class of graal-api with all it calls: some 300 MB, that a static field would keep until the last guard of the JVM. */
    @AfterAll
    static void releaseClasses() {
        classes = null;
    }

    @Test
    @DisplayName("no graal-api class imports HttpComponents 4, springdoc, Snowflake, IBM JCC or Stripe")
    void noRetiredLibraryIsUsed() {
        assertThat(classes.size()).as("classes importees").isGreaterThan(1000);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                        "org.apache.http..", "org.springdoc..", "net.snowflake..", "com.ibm.db2..", "com.stripe..")
                .because("debts 7, 11 and 24; ADR 0094: JDBC drivers are only spoken to through java.sql")
                .check(classes);
    }

    @Test
    @DisplayName("springdoc and Stripe are no longer on the classpath; HttpClient 5 and Snowflake (ADR 0094) are")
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
    @DisplayName("ADR 0094: IBM's DB2 driver (com.ibm.db2:jcc) is never in the image (at most in test scope)")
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
        // The public repository carries none (IBM IPLA license, not redistributable); an operator who replays
        // ExternalDriversTest adds it, in test scope and only once.
        assertThat(found).as("com.ibm.db2 dependencies in " + pom).isLessThanOrEqualTo(1);
    }

    private static String child(org.w3c.dom.Element parent, String tag) {
        org.w3c.dom.NodeList nodes = parent.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().strip();
    }

    @Test
    @DisplayName("a single copy of OkHttp on the classpath (4.12, MinIO's): no more okhttp-jvm 5 pulled in by the OTLP exporter")
    void oneOkHttpOnTheClasspath() throws Exception {
        java.util.List<java.net.URL> copies = java.util.Collections.list(
                DependencyHygieneTest.class.getClassLoader().getResources("okhttp3/OkHttpClient.class"));
        assertThat(copies).as("copies de okhttp3.OkHttpClient: %s", copies).hasSize(1);
        assertThat(present("io.opentelemetry.exporter.sender.jdk.internal.JdkHttpSender")).as("OTLP exporter on the JDK client").isTrue();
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
