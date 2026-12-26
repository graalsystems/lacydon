package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import graal.systems.app.Guard;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0114, decision 5, lot K4 (2026-11-25): <strong>graal-api no longer speaks Kerberos to a customer's
 * KDC</strong>. The test of a kerberized connection goes through an ephemeral run ({@code
 * ConnectionTestRuns}); {@code KerberosSpnego} and its global lock (the SYSTEM property {@code
 * java.security.krb5.conf}, the singleton {@code sun.security.krb5.Config} shared by all tenants) are removed.
 * For the managed KDC, graal-api only does COMPUTATION: derivation of keys and writing of a keytab by hand
 * ({@code KdcKeys}, RFC 3962 string2key without {@code KerberosKey}), PKINIT certificates (BouncyCastle), DER
 * envelope of the KKDCP relay ({@code KdcProxyMessage}) — none of them opens a session.
 *
 * <p>No exception: not even {@code KdcKeys}, which imports nothing from these packages (the guard checks it with
 * the others). Replaces {@code KerberosIsolationTest} (security review of lot H1, finding 9), which admitted
 * {@code KerberosSpnego} alone.</p>
 */
@Guard
class NoKerberosInGraalApiTest {

    /** The Kerberos session APIs of the JDK, Hadoop and Kerby. */
    static final String[] KERBEROS_PACKAGES = {
            "org.ietf.jgss..",                    // GSS-API : GSSManager, GSSContext
            "javax.security.auth.kerberos..",     // KerberosKey (goes through sun.security.krb5.Config), KerberosTicket, KeyTab
            "javax.security.auth.login..",        // LoginContext (JAAS, Krb5LoginModule)
            "com.sun.security.auth.module..",     // Krb5LoginModule
            "sun.security.krb5..",                // the global Config of the JDK
            "javax.security.sasl..",              // SASL GSSAPI (metastore, Kafka)
            "org.apache.hadoop.security.authentication..", // Hadoop SPNEGO
            "org.apache.kerby.."};                // a KDC or a Kerberos client in Java

    /**
     * Hadoop's Kerberos login (STATIC state shared by all tenants). Not all of {@code org.apache.hadoop.security}:
     * {@code HadoopUtils} (legacy warehouse) only takes {@code Credentials} and {@code token.*} from it to WRITE a token
     * file (bytes), without session or KDC.
     */
    private static final String HADOOP_LOGIN = "org\\.apache\\.hadoop\\.security\\.(UserGroupInformation|SecurityUtil|SaslRpcClient"
            + "|SaslRpcServer|HadoopKerberosName|KerberosName|KerberosInfo|Krb5AndCertsSslSocketConnector)(\\$.*)?";

    /** A write of the JDK's Kerberos configuration (system property, or a string that names it). */
    private static final Pattern JDK_KERBEROS_STATE = Pattern.compile(
            "\"(java\\.security\\.krb5\\.[a-z]+|sun\\.security\\.krb5\\.[A-Za-z.]+|javax\\.security\\.auth\\.useSubjectCredsOnly)\"");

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
    @DisplayName("ADR 0114 (K4): no graal-api class uses GSS-API, JAAS, the JDK's Kerberos, SASL, UGI or Kerby")
    void noClassUsesAKerberosApi() {
        assertThat(classes.size()).as("classes importees").isGreaterThan(1000);
        assertThat("org.apache.hadoop.security.UserGroupInformation").matches(HADOOP_LOGIN);
        assertThat("org.apache.hadoop.security.UserGroupInformation$AuthenticationMethod").matches(HADOOP_LOGIN);
        assertThat("org.apache.hadoop.security.Credentials").doesNotMatch(HADOOP_LOGIN);
        noClasses().should().dependOnClassesThat(
                        com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage(KERBEROS_PACKAGES)
                                .or(com.tngtech.archunit.base.DescribedPredicate.<com.tngtech.archunit.core.domain.JavaClass>describe(
                                        "the Kerberos login of Hadoop", c -> c.getName().matches(HADOOP_LOGIN))))
                .because("ADR 0114, decision 5: graal-api no longer speaks Kerberos; the test of a kerberized connection "
                        + "goes through a run, the managed KDC is only computation (KdcKeys)")
                .check(classes);
    }

    @Test
    @DisplayName("ADR 0114 (K4): no graal-api source sets the JDK's global Kerberos configuration")
    void noSourceTouchesTheJdkKerberosState() throws IOException {
        List<Path> offenders;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(NoKerberosInGraalApiTest::touchesJdkState)
                    .toList();
        }
        assertThat(offenders).as("sources that name java.security.krb5.* / sun.security.krb5.* in a string").isEmpty();
        assertThat(JDK_KERBEROS_STATE.matcher("System.setProperty(\"java.security.krb5.conf\", conf)").find())
                .as("the guard recognizes the writing removed with KerberosSpnego").isTrue();
        assertThat(Files.exists(Path.of("src/main/java/graal/systems/system/connection/KerberosSpnego.java"))).isFalse();
    }

    private static boolean touchesJdkState(Path file) {
        try {
            return JDK_KERBEROS_STATE.matcher(Files.readString(file, StandardCharsets.UTF_8)).find();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
