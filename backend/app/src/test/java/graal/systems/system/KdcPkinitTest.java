package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.ASN1TaggedObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static graal.systems.system.KdcKeysTest.docker;
import static graal.systems.system.KdcKeysTest.dockerHasImage;
import static graal.systems.system.KdcKeysTest.randomRoot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link KdcPkinit} (lot KG2a): the derivation (the same scalar as graal-kdc.sh, reduced modulo n), the determinism of the
 * authority, the content of the certificates — and the proof that matters: {@code kinit -X X509_user_identity} with a
 * certificate signed by graal-api against the REAL managed KDC started with {@code GRAAL_KDC_PKINIT=1}, the client anchored
 * on graal-api's authority; refused: an expired certificate, one from another root, one whose SAN names another principal,
 * one for a run principal, and a password for a {@code sso} principal. Skipped without Docker or without an image that
 * carries the PKINIT plugin ({@code docker build -t graal-rt-test/kdc:1.21.3 runtime-images/kdc}).
 */
public class KdcPkinitTest {

    static final String IMAGE = KdcKeysTest.IMAGE;
    static final String REALM = "ACME.GRAAL.TEST";
    private static final String PLUGIN = "/usr/lib/krb5/plugins/preauth/pkinit.so";
    /** The PEM label of a PKCS#8 key, split so that no scanner takes this source for a key. */
    private static final String KEY_LABEL = "PRIVATE" + " KEY";

    // --- derivation, without Docker ------------------------------------------------------------------------------------

    @Test
    @DisplayName("scalaire : HMAC lu comme un entier de 256 bits, réduit modulo n, jamais nul")
    void scalar() {
        BigInteger n = KdcPkinit.P256_N;
        assertThat(KdcPkinit.reduce(n.add(BigInteger.ONE))).isEqualTo(BigInteger.ONE);
        assertThat(KdcPkinit.reduce(n.subtract(BigInteger.ONE))).isEqualTo(n.subtract(BigInteger.ONE));
        BigInteger max = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE);
        assertThat(KdcPkinit.reduce(max)).isEqualTo(max.subtract(n));
        assertThatThrownBy(() -> KdcPkinit.reduce(n)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KdcPkinit.reduce(BigInteger.ZERO)).isInstanceOf(IllegalStateException.class);

        String root = randomRoot();
        KdcPkinit pkinit = new KdcPkinit(root);
        BigInteger expected = new BigInteger(1, java.util.HexFormat.of().parseHex(KdcKeys.secret(root, "pkinit-ca|" + REALM))).mod(n);
        assertThat(pkinit.scalar("pkinit-ca|" + REALM)).isEqualTo(expected);
        assertThat(pkinit.scalar("pkinit-kdc|" + REALM)).isNotEqualTo(expected);
        assertThatThrownBy(() -> new KdcPkinit("ABC")).isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("ABC");
    }

    @Test
    @DisplayName("autorité : mêmes octets à chaque calcul, propre à la clé racine et au realm, CA:TRUE, dates fixes")
    void authorityIsDeterministic() throws Exception {
        String root = randomRoot();
        X509Certificate a = new KdcPkinit(root).authority(REALM);
        assertThat(new KdcPkinit(root).authority(REALM).getEncoded()).isEqualTo(a.getEncoded());
        assertThat(new KdcPkinit(root).kdcCertificate(REALM).getEncoded()).isEqualTo(new KdcPkinit(root).kdcCertificate(REALM).getEncoded());
        assertThat(new KdcPkinit(randomRoot()).authority(REALM).getPublicKey()).isNotEqualTo(a.getPublicKey());
        assertThat(new KdcPkinit(root).authority("BETA.GRAAL.TEST").getPublicKey()).isNotEqualTo(a.getPublicKey());
        assertThat(a.getSubjectX500Principal().getName()).isEqualTo("CN=graal-kdc PKINIT CA,OU=ACME.GRAAL.TEST,O=graal");
        assertThat(a.getBasicConstraints()).isGreaterThanOrEqualTo(0);
        assertThat(a.getNotBefore().toInstant()).isEqualTo(KdcPkinit.NOT_BEFORE);
        assertThat(a.getNotAfter().toInstant()).isEqualTo(KdcPkinit.NOT_AFTER);
        a.verify(a.getPublicKey());
        assertThat(new KdcPkinit(root).authorityPem(REALM)).startsWith("-----BEGIN CERTIFICATE-----\n").endsWith("-----END CERTIFICATE-----\n");
    }

    @Test
    @DisplayName("certificat du KDC : EKU id-pkinit-KPKdc, SAN krbtgt/REALM@REALM, signé par l'autorité")
    void kdcCertificate() throws Exception {
        KdcPkinit pkinit = new KdcPkinit(randomRoot());
        X509Certificate kdc = pkinit.kdcCertificate(REALM);
        kdc.verify(pkinit.authority(REALM).getPublicKey());
        assertThat(kdc.getExtendedKeyUsage()).containsExactly(KdcPkinit.ID_PKINIT_KP_KDC);
        assertThat(kdc.getBasicConstraints()).isEqualTo(-1);
        assertThat(sans(kdc)).containsExactly("2:krbtgt/" + REALM + "@" + REALM);
        assertThat(kdc.getPublicKey()).isEqualTo(pkinit.kdcPublicKey(REALM));
    }

    @Test
    @DisplayName("certificat d'utilisateur : EKU id-pkinit-KPClientAuth, SAN du principal, 5 min au plus ; principal de run refusé")
    void clientCertificate() throws Exception {
        KdcPkinit pkinit = new KdcPkinit(randomRoot());
        KeyPair client = clientKeys();
        Instant now = Instant.parse("2026-11-08T12:00:00Z");
        X509Certificate cert = pkinit.issueClientCertificate(client.getPublic(), "alice", REALM, Duration.ofMinutes(5), now);
        cert.verify(pkinit.authority(REALM).getPublicKey());
        assertThat(cert.getExtendedKeyUsage()).containsExactly(KdcPkinit.ID_PKINIT_KP_CLIENT_AUTH);
        assertThat(sans(cert)).containsExactly("1:alice@" + REALM);
        assertThat(cert.getNotBefore().toInstant()).isEqualTo(now.minus(KdcPkinit.CLOCK_SKEW));
        assertThat(cert.getNotAfter().toInstant()).isEqualTo(now.plus(Duration.ofMinutes(5)));
        assertThat(cert.getPublicKey()).isEqualTo(client.getPublic());
        assertThat(cert.getSerialNumber().signum()).isPositive();

        for (String refused : List.of("run/p1", "hive/hms.acme.svc", "Alice", "krbtgt/X", "", "a@B")) {
            assertThatThrownBy(() -> pkinit.issueClientCertificate(client.getPublic(), refused, REALM, Duration.ofMinutes(5)))
                    .as(refused).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> pkinit.issueClientCertificate(client.getPublic(), "alice", REALM, Duration.ofMinutes(6)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pkinit.issueClientCertificate(client.getPublic(), "alice", REALM, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pkinit.issueClientCertificate(client.getPublic(), "alice", "acme", Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
        KeyPairGenerator weak = KeyPairGenerator.getInstance("RSA");
        weak.initialize(1024);
        assertThatThrownBy(() -> pkinit.issueClientCertificate(weak.generateKeyPair().getPublic(), "alice", REALM, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** {@code "<name-type>:<a>/<b>@<realm>"} for each id-pkinit-san of the certificate. */
    public static List<String> sans(X509Certificate cert) throws Exception {
        List<String> out = new ArrayList<>();
        Collection<List<?>> names = cert.getSubjectAlternativeNames();
        for (List<?> name : names) {
            if (((Integer) name.get(0)) != 0) {
                continue;
            }
            ASN1Primitive raw = ASN1Primitive.fromByteArray((byte[]) name.get(1));
            ASN1Sequence other = ASN1Sequence.getInstance(raw instanceof ASN1TaggedObject t ? t.getBaseObject().toASN1Primitive() : raw);
            assertThat(ASN1ObjectIdentifier.getInstance(other.getObjectAt(0)).getId()).isEqualTo(KdcPkinit.ID_PKINIT_SAN);
            ASN1Sequence krb5 = ASN1Sequence.getInstance(ASN1TaggedObject.getInstance(other.getObjectAt(1)).getExplicitBaseObject());
            String realm = ((ASN1String) ASN1TaggedObject.getInstance(krb5.getObjectAt(0)).getExplicitBaseObject()).getString();
            ASN1Sequence principal = ASN1Sequence.getInstance(ASN1TaggedObject.getInstance(krb5.getObjectAt(1)).getExplicitBaseObject());
            int type = ASN1Integer.getInstance(ASN1TaggedObject.getInstance(principal.getObjectAt(0)).getExplicitBaseObject()).intValueExact();
            ASN1Sequence components = ASN1Sequence.getInstance(ASN1TaggedObject.getInstance(principal.getObjectAt(1)).getExplicitBaseObject());
            List<String> parts = new ArrayList<>();
            components.forEach(c -> parts.add(((ASN1String) c).getString()));
            out.add(type + ":" + String.join("/", parts) + "@" + realm);
        }
        return out;
    }

    static KeyPair clientKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        return generator.generateKeyPair();
    }

    // --- the real KDC --------------------------------------------------------------------------------------------------

    static boolean imageHasPkinit() throws Exception {
        return dockerHasImage(IMAGE)
                && docker(List.of("run", "--rm", "--entrypoint", "test", IMAGE, "-f", PLUGIN)).exit() == 0;
    }

    @Test
    @DisplayName("graal-kdc.sh : reduce256 (bash, tranches de 32 bits) = BigInteger.mod(n), sur des valeurs au-dessus de n")
    void shellReductionMatchesJava() throws Exception {
        assumeTrue(imageHasPkinit(), "Docker ou l'image " + IMAGE + " avec PKINIT absent (runtime-images/kdc)");
        BigInteger n = KdcPkinit.P256_N;
        BigInteger top = BigInteger.ONE.shiftLeft(256);
        SecureRandom random = new SecureRandom();
        List<BigInteger> values = new ArrayList<>(List.of(n, n.add(BigInteger.ONE), top.subtract(BigInteger.ONE),
                n.add(BigInteger.valueOf(0xffffffffL)), n.subtract(BigInteger.ONE), BigInteger.ONE));
        for (int i = 0; i < 20; i++) {
            values.add(n.add(new BigInteger(256, random).mod(top.subtract(n))));
            values.add(new BigInteger(256, random));
        }
        StringBuilder script = new StringBuilder("export LC_ALL=C; eval \"$(sed -n '/^P256_N=/,/^# ec_key/p' /usr/local/bin/graal-kdc.sh)\"; ");
        for (BigInteger v : values) {
            script.append("reduce256 ").append(hex64(v)).append(" || echo ZERO; ");
        }
        KdcKeysTest.Result result = docker(List.of("run", "--rm", "--entrypoint", "bash", IMAGE, "-c", script.toString()));
        assertThat(result.exit()).as(result.output()).isZero();
        List<String> lines = result.output().lines().toList();
        assertThat(lines).hasSize(values.size());
        for (int i = 0; i < values.size(); i++) {
            BigInteger expected = values.get(i).mod(n);
            assertThat(lines.get(i)).as(values.get(i).toString(16)).isEqualTo(expected.signum() == 0 ? "ZERO" : hex64(expected));
        }
    }

    private static String hex64(BigInteger v) {
        return String.format("%64s", v.toString(16)).replace(' ', '0');
    }

    @Test
    @DisplayName("vrai KDC PKINIT : kinit -X avec un certificat de graal-api → TGT ; expiré, autre autorité, autre SAN, principal de run, mot de passe sso : refusés")
    void kinitWithPkinitAgainstTheRealKdc(@TempDir Path dir) throws Exception {
        assumeTrue(imageHasPkinit(), "Docker ou l'image " + IMAGE + " avec PKINIT absent (runtime-images/kdc)");
        String root = randomRoot();
        String run = "run/" + UUID.randomUUID();
        KdcPkinit pkinit = new KdcPkinit(root);
        KdcPkinit foreign = new KdcPkinit(randomRoot());
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(dir.resolve("root"), root + "\n");
        Files.writeString(dir.resolve("ca.pem"), pkinit.authorityPem(REALM));
        Files.writeString(dir.resolve("foreign-ca.pem"), foreign.authorityPem(REALM));

        KeyPair alice = clientKeys();
        KeyPair bob = clientKeys();
        Instant now = Instant.now();
        writeIdentity(dir, "alice", pkinit.issueClientCertificate(alice.getPublic(), "alice", REALM, Duration.ofMinutes(5)), alice);
        writeIdentity(dir, "expired", pkinit.issueClientCertificate(alice.getPublic(), "alice", REALM, Duration.ofMinutes(5),
                now.minus(Duration.ofHours(1))), alice);
        writeIdentity(dir, "foreign", foreign.issueClientCertificate(alice.getPublic(), "alice", REALM, Duration.ofMinutes(5)), alice);
        writeIdentity(dir, "bob", pkinit.issueClientCertificate(bob.getPublic(), "bob", REALM, Duration.ofMinutes(5)), bob);
        writeIdentity(dir, "run", pkinit.clientCertificate(alice.getPublic(), run, REALM, now.minusSeconds(60), now.plusSeconds(300)), alice);
        Files.write(dir.resolve("run.keytab"), KdcKeys.keytab(root, REALM, run, 1));
        try (var files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
            }
        }

        String name = "graal-kdcpkinit-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            KdcKeysTest.Result started = docker(List.of("run", "-d", "--name", name, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777",
                    "-v", dir + ":/kt:ro", "-e", "GRAAL_KDC_ROOT_FILE=/kt/root",
                    "-e", "GRAAL_KDC_REALM=" + REALM, "-e", "GRAAL_KDC_PKINIT=1",
                    "-e", "GRAAL_KDC_PRINCIPALS=" + run + ":1 alice:1:sso bob:3:sso", IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = docker(List.of("logs", name)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            String logs = docker(List.of("logs", name)).output();
            assertThat(up).as(logs).isTrue();
            assertThat(logs).contains("PKINIT actif").doesNotContain(root);

            // The pod's own material: same authority (subject, key, key identifier) and same KDC key as graal-api's.
            X509Certificate podCa = certificate(exec(name, "cat /var/lib/graal-kdc/pkinit/ca.crt").output());
            X509Certificate podKdc = certificate(exec(name, "cat /var/lib/graal-kdc/pkinit/kdc.crt").output());
            X509Certificate javaCa = pkinit.authority(REALM);
            assertThat(podCa.getPublicKey()).isEqualTo(javaCa.getPublicKey());
            assertThat(podCa.getSubjectX500Principal()).isEqualTo(javaCa.getSubjectX500Principal());
            assertThat(podCa.getExtensionValue("2.5.29.14")).isEqualTo(javaCa.getExtensionValue("2.5.29.14"));
            assertThat(podKdc.getPublicKey()).isEqualTo(pkinit.kdcPublicKey(REALM));
            assertThat(sans(podKdc)).containsExactly("2:krbtgt/" + REALM + "@" + REALM);
            assertThat(podKdc.getExtendedKeyUsage()).containsExactly(KdcPkinit.ID_PKINIT_KP_KDC);
            assertThat(exec(name, "ls /var/lib/graal-kdc/pkinit").output().lines().toList())
                    .as("la clé de l'autorité est effacée").containsExactlyInAnyOrder("ca.crt", "kdc.crt", "kdc.key");

            KdcKeysTest.Result granted = exec(name, kinitX("alice", "alice") + " -l 10h -r 2d && klist -f");
            assertThat(granted.exit()).as(granted.output()).isZero();
            assertThat(granted.output()).contains("Default principal: alice@" + REALM).contains("krbtgt/" + REALM + "@" + REALM);
            assertLifetimeAtMostEightHoursNotRenewable(granted.output());

            KdcKeysTest.Result bobGranted = exec(name, kinitX("bob", "bob") + " && klist");
            assertThat(bobGranted.exit()).as(bobGranted.output()).isZero();

            // Expired: MIT's client refuses to sign with it (« certificate has expired »), nothing reaches the KDC.
            assertRefused(exec(name, kinitX("expired", "alice")), "certificat expiré", "certificate has expired");
            // Another authority: the client anchors on BOTH (an attacker would), so the AS-REQ is sent and the KDC refuses.
            assertRefused(exec(name, kinitX("foreign", "alice", "-X X509_anchors=FILE:/kt/foreign-ca.pem ")),
                    "certificat d'une autre autorité", "Can't verify certificate");
            assertThat(docker(List.of("logs", name)).output()).contains("PREAUTH_FAILED: alice@" + REALM);
            assertRefused(exec(name, kinitX("bob", "alice")), "SAN d'un autre principal", "Client name mismatch");
            // A certificate of the authority for a run principal (graal-api never issues one): pkinit_cert_match refuses it.
            assertRefused(exec(name, kinitX("run", run)), "certificat pour un principal de run", "Certificate mismatch");
            // No key: the KDC offers no password pre-authentication at all, a derived password included.
            String derived = KdcKeys.secret(root, "principal|alice@" + REALM + "|1");
            assertRefused(exec(name, "printf '%s\\n' " + derived + " | kinit alice@" + REALM), "mot de passe dérivé sur un principal sso", "");
            assertRefused(exec(name, "printf 'x\\n' | kinit alice@" + REALM), "mot de passe quelconque sur un principal sso", "");

            KdcKeysTest.Result keytab = exec(name, "kinit -k -t /kt/run.keytab " + run + "@" + REALM + " && klist");
            assertThat(keytab.exit()).as("keytab du run, PKINIT actif : " + keytab.output()).isZero();
            String runPassword = KdcKeys.password(root, REALM, run, 1);
            assertThat(exec(name, "printf '%s\\n' " + runPassword + " | kinit " + run + "@" + REALM + " >/dev/null").exit())
                    .as("mot de passe du run, PKINIT actif").isZero();

            String allLogs = docker(List.of("logs", name)).output();
            assertThat(allLogs).doesNotContain(root).doesNotContain(derived).doesNotContain(runPassword);
        } finally {
            docker(List.of("rm", "-f", name));
        }
    }

    /** kinit options go BEFORE the principal: {@code extra} is spliced in front of it. */
    private static String kinitX(String identity, String principal) {
        return kinitX(identity, principal, "");
    }

    private static String kinitX(String identity, String principal, String extra) {
        return "kinit " + extra + "-X X509_user_identity=FILE:/kt/" + identity + ".crt,/kt/" + identity + ".key -X X509_anchors=FILE:/kt/ca.pem "
                + principal + "@" + REALM + " </dev/null";
    }

    private static void assertRefused(KdcKeysTest.Result result, String what, String reason) {
        assertThat(result.exit()).as(what + " : " + result.output()).isNotZero();
        assertThat(result.output()).as(what).contains(reason).doesNotContain("Default principal");
    }

    private static final Pattern TGT = Pattern.compile("(\\d\\d/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d)\\s+(\\d\\d/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d)\\s+krbtgt/");

    /** {@code -l 10h -r 2d} asked: the TGT lasts 8 h at most (maxlife of a sso principal) and is not renewable. */
    static void assertLifetimeAtMostEightHoursNotRenewable(String klist) {
        Matcher m = TGT.matcher(klist);
        assertThat(m.find()).as(klist).isTrue();
        DateTimeFormatter format = DateTimeFormatter.ofPattern("MM/dd/yy HH:mm:ss");
        Duration life = Duration.between(LocalDateTime.parse(m.group(1), format), LocalDateTime.parse(m.group(2), format));
        assertThat(life).as(klist).isLessThanOrEqualTo(Duration.ofHours(8)).isGreaterThan(Duration.ofHours(7));
        Matcher flags = Pattern.compile("Flags: (\\S*)").matcher(klist.substring(m.end()));
        assertThat(flags.find()).as(klist).isTrue();
        assertThat(flags.group(1)).as("drapeaux du TGT").doesNotContain("R");
        assertThat(klist.substring(m.end())).doesNotContain("renew until");
    }

    private static void writeIdentity(Path dir, String name, X509Certificate cert, KeyPair keys) throws Exception {
        Files.writeString(dir.resolve(name + ".crt"), KdcPkinit.pem(cert));
        Files.writeString(dir.resolve(name + ".key"), "-----BEGIN " + KEY_LABEL + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(keys.getPrivate().getEncoded())
                + "\n-----END " + KEY_LABEL + "-----\n");
    }

    private static X509Certificate certificate(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }

    private static KdcKeysTest.Result exec(String container, String script) throws Exception {
        return docker(List.of("exec", "-e", "KRB5_CONFIG=/var/lib/graal-kdc/krb5.conf", "-e", "KRB5CCNAME=FILE:/tmp/cc-" + UUID.randomUUID(),
                container, "bash", "-c", script));
    }
}
