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
import graal.systems.app.Garde;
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
 * ADR 0114, décision 5, lot K4 (2026-11-25) : <strong>graal-api ne parle plus Kerberos au KDC d'un client</strong>. Le
 * test d'une connexion kerbérisée passe par un run éphémère ({@code ConnectionTestRuns}) ; {@code KerberosSpnego} et
 * son verrou global (la propriété SYSTÈME {@code java.security.krb5.conf}, le singleton {@code sun.security.krb5.Config}
 * partagés par tous les locataires) sont retirés. Pour le KDC géré, graal-api ne fait que du CALCUL : dérivation des
 * clés et écriture d'une keytab à la main ({@code KdcKeys}, string2key RFC 3962 sans {@code KerberosKey}), certificats
 * PKINIT (BouncyCastle), enveloppe DER du relais KKDCP ({@code KdcProxyMessage}) — aucun d'eux n'ouvre de session.
 *
 * <p>Aucune exception : pas même {@code KdcKeys}, qui n'importe rien de ces paquets (le garde le vérifie avec les
 * autres). Remplace {@code KerberosIsolationTest} (revue de sécurité du lot H1, constat 9), qui admettait la seule
 * {@code KerberosSpnego}.</p>
 */
@Garde
class NoKerberosInGraalApiTest {

    /** Les API de session Kerberos du JDK, de Hadoop et de Kerby. */
    static final String[] KERBEROS_PACKAGES = {
            "org.ietf.jgss..",                    // GSS-API : GSSManager, GSSContext
            "javax.security.auth.kerberos..",     // KerberosKey (passe par sun.security.krb5.Config), KerberosTicket, KeyTab
            "javax.security.auth.login..",        // LoginContext (JAAS, Krb5LoginModule)
            "com.sun.security.auth.module..",     // Krb5LoginModule
            "sun.security.krb5..",                // le Config global du JDK
            "javax.security.sasl..",              // SASL GSSAPI (métastore, Kafka)
            "org.apache.hadoop.security.authentication..", // SPNEGO de Hadoop
            "org.apache.kerby.."};                // un KDC ou un client Kerberos en Java

    /**
     * Le login Kerberos de Hadoop (état STATIQUE partagé par tous les locataires). Pas tout {@code org.apache.hadoop.security} :
     * {@code HadoopUtils} (entrepôt hérité) n'y prend que {@code Credentials} et {@code token.*} pour ÉCRIRE un fichier
     * de jetons (des octets), sans session ni KDC.
     */
    private static final String HADOOP_LOGIN = "org\\.apache\\.hadoop\\.security\\.(UserGroupInformation|SecurityUtil|SaslRpcClient"
            + "|SaslRpcServer|HadoopKerberosName|KerberosName|KerberosInfo|Krb5AndCertsSslSocketConnector)(\\$.*)?";

    /** Une écriture de la configuration Kerberos du JDK (propriété système, ou chaîne qui la nomme). */
    private static final Pattern JDK_KERBEROS_STATE = Pattern.compile(
            "\"(java\\.security\\.krb5\\.[a-z]+|sun\\.security\\.krb5\\.[A-Za-z.]+|javax\\.security\\.auth\\.useSubjectCredsOnly)\"");

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("graal.systems");
    }

    @Test
    @DisplayName("ADR 0114 (K4) : aucune classe de graal-api n'utilise GSS-API, JAAS, Kerberos du JDK, SASL, UGI ni Kerby")
    void noClassUsesAKerberosApi() {
        assertThat(classes.size()).as("classes importees").isGreaterThan(1000);
        assertThat("org.apache.hadoop.security.UserGroupInformation").matches(HADOOP_LOGIN);
        assertThat("org.apache.hadoop.security.UserGroupInformation$AuthenticationMethod").matches(HADOOP_LOGIN);
        assertThat("org.apache.hadoop.security.Credentials").doesNotMatch(HADOOP_LOGIN);
        noClasses().should().dependOnClassesThat(
                        com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage(KERBEROS_PACKAGES)
                                .or(com.tngtech.archunit.base.DescribedPredicate.<com.tngtech.archunit.core.domain.JavaClass>describe(
                                        "the Kerberos login of Hadoop", c -> c.getName().matches(HADOOP_LOGIN))))
                .because("ADR 0114, décision 5 : graal-api ne parle plus Kerberos ; le test d'une connexion kerbérisée "
                        + "passe par un run, le KDC géré n'est que du calcul (KdcKeys)")
                .check(classes);
    }

    @Test
    @DisplayName("ADR 0114 (K4) : aucune source de graal-api ne pose la configuration Kerberos globale du JDK")
    void noSourceTouchesTheJdkKerberosState() throws IOException {
        List<Path> offenders;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(NoKerberosInGraalApiTest::touchesJdkState)
                    .toList();
        }
        assertThat(offenders).as("sources qui nomment java.security.krb5.* / sun.security.krb5.* dans une chaîne").isEmpty();
        assertThat(JDK_KERBEROS_STATE.matcher("System.setProperty(\"java.security.krb5.conf\", conf)").find())
                .as("le garde reconnaît l'écriture retirée avec KerberosSpnego").isTrue();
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
